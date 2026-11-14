package com.kurisute.ihou_x;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persistent disk cache for the game's static assets (the WebGL wasm, Unity
 * asset bundles, images, page bundles). WebView's own HTTP cache evicts the
 * multi-megabyte game payload between launches, so it was re-downloaded every
 * start. Responses are stored only when HTTP allows it (no no-store, acceptable
 * Vary, validators or freshness); stale entries are revalidated with
 * If-None-Match / If-Modified-Since and 304s are served from disk.
 */
final class AssetCache {

    private static final String TAG = "DmmCache";
    private static final long MAX_TOTAL_BYTES = 1024L * 1024 * 1024;
    private static final long MAX_FILE_BYTES = 128L * 1024 * 1024;
    private static final long TOUCH_INTERVAL_MS = 3600_000L;
    private static final long IMMUTABLE_TTL_MS = 365L * 24 * 3600 * 1000;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    private static final String[] HOSTS = {
            "media.games.dmm.co.jp",
            "media.games.dmm.com",
            "play.games.dmm.co.jp"
    };

    private static final String[] REPLAY_HEADERS = {
            "content-language",
            "accept-ranges",
            "timing-allow-origin",
            "cross-origin-resource-policy",
            "access-control-allow-origin",
            "access-control-allow-credentials",
            "access-control-expose-headers",
            "access-control-allow-headers",
            "access-control-max-age"
    };

    private final File dir;
    private final Object initLock = new Object();
    private final ConcurrentHashMap<String, Object> keyLocks = new ConcurrentHashMap<>();
    private volatile boolean initialized;
    private long totalBytes;

    AssetCache(Context context) {
        dir = new File(context.getFilesDir(), "asset-cache");
    }

    void init() {
        synchronized (initLock) {
            if (initialized) {
                return;
            }
            if (!dir.isDirectory() && !dir.mkdirs()) {
                initialized = true;
                return;
            }
            File[] files = dir.listFiles();
            long total = 0;
            long now = System.currentTimeMillis();
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    if (name.endsWith(".tmp")) {
                        if (now - f.lastModified() > TOUCH_INTERVAL_MS) {
                            f.delete();
                        }
                        continue;
                    }
                    if (name.endsWith(".m") || name.length() != 40) {
                        continue;
                    }
                    File meta = new File(dir, name + ".m");
                    if (!meta.isFile()) {
                        f.delete();
                        continue;
                    }
                    total += f.length();
                }
            }
            totalBytes = total;
            initialized = true;
            Log.d(TAG, "init entries=" + (files == null ? 0 : files.length) + " bytes=" + total);
        }
    }

    long totalBytes() {
        init();
        synchronized (initLock) {
            return totalBytes;
        }
    }

    String statsJson() {
        init();
        long bytes;
        synchronized (initLock) {
            bytes = totalBytes;
        }
        int entries = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.getName().endsWith(".m")) {
                    entries++;
                }
            }
        }
        return "{\"bytes\":" + bytes + ",\"entries\":" + entries + "}";
    }

    long clear() {
        init();
        long freed = 0;
        synchronized (initLock) {
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    long len = f.length();
                    if (f.delete()) {
                        freed += len;
                    }
                }
            }
            totalBytes = 0;
        }
        Log.d(TAG, "cleared bytes=" + freed);
        return freed;
    }

    WebResourceResponse handle(WebView view, WebResourceRequest request) {
        if (request == null) {
            return null;
        }
        Uri uri = request.getUrl();
        if (uri == null) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !scheme.equalsIgnoreCase("https")) {
            return null;
        }
        if (request.isForMainFrame() || !"GET".equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        String host = uri.getHost();
        if (host == null || !hostAllowed(host.toLowerCase(Locale.US), uri.getPath())) {
            return null;
        }
        String path = uri.getPath();
        if (path != null) {
            String lower = path.toLowerCase(Locale.US);
            if (lower.endsWith(".html") || lower.endsWith(".htm")) {
                return null;
            }
        }
        String url = uri.toString();
        Map<String, String> headers = request.getRequestHeaders();
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k != null && k.equalsIgnoreCase("range") && v != null && !v.trim().isEmpty()) {
                    Log.d(TAG, "skip range " + url);
                    return null;
                }
            }
        }
        String key = sha1(url + "\n" + nullToEmpty(headerValue(headers, "origin")));
        Object lock = keyLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            try {
                return resolve(key, url, headers);
            } catch (Throwable t) {
                Log.w(TAG, "intercept failed " + url, t);
                return null;
            }
        }
    }

    private WebResourceResponse resolve(String key, String url, Map<String, String> headers)
            throws IOException {
        init();
        Entry entry = readEntry(key);
        if (entry != null && !entry.data.isFile()) {
            entry = null;
        }
        long now = System.currentTimeMillis();
        if (entry != null && !entry.mustRevalidate && now < entry.expiresAt) {
            return serve(entry, "hit");
        }

        Fetched f = fetch(url, headers, entry);
        if (f == null) {
            return null;
        }
        if (f.notModified) {
            if (entry == null) {
                return null;
            }
            long exp = expiresAt(f.cacheControl, f.expiresHeader, now);
            if (hasDirective(f.cacheControl, "no-cache") || exp <= now) {
                exp = now + 60000L;
            }
            entry.expiresAt = exp;
            entry.mustRevalidate = hasDirective(f.cacheControl, "must-revalidate");
            writeMeta(key, entry);
            return serve(entry, "revalidated");
        }

        if (f.cacheable) {
            Entry stored = store(key, url, f);
            if (stored != null) {
                return serve(stored, "stored");
            }
        }
        return serveTemp(f);
    }

    private Fetched fetch(String url, Map<String, String> headers, Entry prev) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept-Encoding", "identity");

        boolean hasCookie = false;
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || v == null) {
                    continue;
                }
                String lk = k.toLowerCase(Locale.US);
                if (lk.equals("cookie")) {
                    hasCookie = true;
                }
                if (lk.equals("host") || lk.equals("connection") || lk.equals("content-length")
                        || lk.equals("transfer-encoding") || lk.equals("accept-encoding")
                        || lk.equals("range") || lk.equals("if-none-match")
                        || lk.equals("if-modified-since") || lk.equals("upgrade")
                        || lk.equals("expect") || lk.equals("te")) {
                    continue;
                }
                try {
                    conn.setRequestProperty(k, v);
                } catch (Exception ignored) {
                }
            }
        }
        if (!hasCookie) {
            try {
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null && !cookie.isEmpty()) {
                    conn.setRequestProperty("Cookie", cookie);
                }
            } catch (Exception ignored) {
            }
        }
        if (prev != null) {
            if (prev.etag != null) {
                conn.setRequestProperty("If-None-Match", prev.etag);
            }
            if (prev.lastModified != null) {
                conn.setRequestProperty("If-Modified-Since", prev.lastModified);
            }
        }

        Fetched f = new Fetched();
        f.url = url;
        f.code = conn.getResponseCode();
        f.reason = conn.getResponseMessage();
        if (f.reason == null) {
            f.reason = "";
        }

        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            String k = e.getKey();
            if (k != null && k.equalsIgnoreCase("Set-Cookie") && e.getValue() != null) {
                for (String v : e.getValue()) {
                    try {
                        CookieManager.getInstance().setCookie(conn.getURL().toString(), v);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        if (f.code == HttpURLConnection.HTTP_NOT_MODIFIED) {
            f.notModified = true;
            f.cacheControl = conn.getHeaderField("Cache-Control");
            f.expiresHeader = conn.getHeaderField("Expires");
            return f;
        }

        String contentType = conn.getContentType();
        splitContentType(contentType, f);
        f.headers = replayHeaders(conn);
        f.etag = conn.getHeaderField("ETag");
        f.lastModified = conn.getHeaderField("Last-Modified");
        f.cacheControl = conn.getHeaderField("Cache-Control");
        f.expiresHeader = conn.getHeaderField("Expires");
        String vary = conn.getHeaderField("Vary");
        String contentEncoding = conn.getHeaderField("Content-Encoding");

        InputStream in = f.code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in == null) {
            in = new ByteArrayInputStream(new byte[0]);
        }
        File tmp = File.createTempFile("dl-", ".tmp", dir);
        long size = 0;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp))) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                size += n;
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
        f.temp = tmp;
        f.size = size;

        long now = System.currentTimeMillis();
        long exp = expiresAt(f.cacheControl, f.expiresHeader, now);
        boolean noCache = hasDirective(f.cacheControl, "no-cache");
        if (noCache) {
            exp = 0;
        }
        // Unity Addressables bundles are content-addressed (32-hex filename)
        // yet the CDN marks them no-store; caching them is safe because any
        // update changes the filename.
        boolean immutableAsset = isContentAddressedBundle(url);
        if (immutableAsset && exp <= now) {
            exp = now + IMMUTABLE_TTL_MS;
        }
        f.expiresAt = exp;
        f.mustRevalidate = !immutableAsset && hasDirective(f.cacheControl, "must-revalidate");
        boolean hasValidator = f.etag != null || f.lastModified != null;
        boolean encodingOk = contentEncoding == null || contentEncoding.equalsIgnoreCase("identity");
        boolean setCookie = hasSetCookie(conn);
        f.cacheable = f.code == 200
                && (immutableAsset || !hasDirective(f.cacheControl, "no-store"))
                && encodingOk
                && varyOk(vary)
                && !setCookie
                && size > 0
                && size <= MAX_FILE_BYTES
                && (immutableAsset || hasValidator || exp > now);
        if (!f.cacheable && size >= 65536) {
            StringBuilder why = new StringBuilder();
            if (f.code != 200) {
                why.append("code=").append(f.code).append(' ');
            }
            if (hasDirective(f.cacheControl, "no-store")) {
                why.append("no-store ");
            }
            if (!encodingOk) {
                why.append("encoding=").append(contentEncoding).append(' ');
            }
            if (!varyOk(vary)) {
                why.append("vary=").append(vary).append(' ');
            }
            if (setCookie) {
                why.append("set-cookie ");
            }
            if (size <= 0) {
                why.append("empty ");
            }
            if (size > MAX_FILE_BYTES) {
                why.append("too-big ");
            }
            if (!hasValidator && exp <= now) {
                why.append("no-validator ");
            }
            why.append("cc=").append(f.cacheControl).append(' ');
            Log.d(TAG, "skip " + why + url);
        }
        return f;
    }

    private Entry store(String key, String url, Fetched f) {
        File data = new File(dir, key);
        if (!f.temp.renameTo(data)) {
            f.temp.delete();
            return null;
        }
        Entry entry = new Entry();
        entry.url = url;
        entry.mime = f.mime;
        entry.charset = f.charset;
        entry.etag = f.etag;
        entry.lastModified = f.lastModified;
        entry.expiresAt = f.expiresAt;
        entry.mustRevalidate = f.mustRevalidate;
        entry.headers = f.headers;
        entry.data = data;
        writeMeta(key, entry);
        synchronized (initLock) {
            totalBytes += f.size;
        }
        evict(key);
        return entry;
    }

    private WebResourceResponse serve(Entry entry, String how) {
        try {
            FileInputStream in = new FileInputStream(entry.data);
            touch(entry.data);
            Map<String, String> headers = new LinkedHashMap<>(entry.headers);
            headers.put("Content-Length", String.valueOf(entry.data.length()));
            Log.d(TAG, how + " " + entry.data.length() + " " + entry.url);
            return new WebResourceResponse(entry.mime, entry.charset, 200, "OK", headers, in);
        } catch (IOException ex) {
            return null;
        }
    }

    private WebResourceResponse serveTemp(Fetched f) {
        if (f.temp == null) {
            return null;
        }
        try {
            FileInputStream in = new FileInputStream(f.temp);
            Map<String, String> headers = new LinkedHashMap<>(f.headers);
            headers.put("Content-Length", String.valueOf(f.size));
            Log.d(TAG, "pass " + f.code + " " + f.size + " " + f.url);
            return new WebResourceResponse(f.mime, f.charset, f.code, f.reason, headers,
                    new DeleteOnClose(in, f.temp));
        } catch (IOException ex) {
            f.temp.delete();
            return null;
        }
    }

    private Entry readEntry(String key) {
        File meta = new File(dir, key + ".m");
        File data = new File(dir, key);
        if (!meta.isFile() || !data.isFile()) {
            return null;
        }
        try {
            JSONObject o = new JSONObject(readText(meta));
            Entry entry = new Entry();
            entry.url = o.optString("url");
            entry.mime = o.optString("mime", "application/octet-stream");
            entry.charset = o.has("charset") && !o.isNull("charset") ? o.optString("charset") : null;
            entry.etag = o.has("etag") && !o.isNull("etag") ? o.optString("etag") : null;
            entry.lastModified = o.has("lm") && !o.isNull("lm") ? o.optString("lm") : null;
            entry.expiresAt = o.optLong("exp");
            entry.mustRevalidate = o.optBoolean("mr");
            entry.headers = new LinkedHashMap<>();
            JSONObject h = o.optJSONObject("headers");
            if (h != null) {
                for (Iterator<String> it = h.keys(); it.hasNext(); ) {
                    String k = it.next();
                    entry.headers.put(k, h.optString(k));
                }
            }
            entry.data = data;
            return entry;
        } catch (Exception ex) {
            return null;
        }
    }

    private void writeMeta(String key, Entry entry) {
        try {
            JSONObject o = new JSONObject();
            o.put("url", entry.url);
            o.put("mime", entry.mime);
            o.put("charset", entry.charset == null ? JSONObject.NULL : entry.charset);
            o.put("etag", entry.etag == null ? JSONObject.NULL : entry.etag);
            o.put("lm", entry.lastModified == null ? JSONObject.NULL : entry.lastModified);
            o.put("exp", entry.expiresAt);
            o.put("mr", entry.mustRevalidate);
            o.put("stored", System.currentTimeMillis());
            JSONObject h = new JSONObject();
            for (Map.Entry<String, String> e : entry.headers.entrySet()) {
                h.put(e.getKey(), e.getValue());
            }
            o.put("headers", h);
            File meta = new File(dir, key + ".m");
            File tmp = new File(dir, key + ".m.tmp");
            try (OutputStream out = new FileOutputStream(tmp)) {
                out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(meta)) {
                tmp.delete();
            }
        } catch (Exception ignored) {
        }
    }

    private void evict(String keepKey) {
        long total;
        synchronized (initLock) {
            total = totalBytes;
        }
        if (total <= MAX_TOTAL_BYTES) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        List<File> data = new ArrayList<>();
        for (File f : files) {
            if (f.getName().length() == 40) {
                data.add(f);
            }
        }
        data.sort(Comparator.comparingLong(File::lastModified));
        for (File f : data) {
            synchronized (initLock) {
                if (totalBytes <= MAX_TOTAL_BYTES * 9 / 10) {
                    return;
                }
            }
            if (f.getName().equals(keepKey)) {
                continue;
            }
            long len = f.length();
            if (f.delete()) {
                new File(dir, f.getName() + ".m").delete();
                synchronized (initLock) {
                    totalBytes -= len;
                    if (totalBytes < 0) {
                        totalBytes = 0;
                    }
                }
            }
        }
    }

    private void touch(File f) {
        long now = System.currentTimeMillis();
        if (now - f.lastModified() > TOUCH_INTERVAL_MS) {
            f.setLastModified(now);
        }
    }

    private static boolean hostAllowed(String host, String path) {
        if (host.endsWith(".cloudfront.net")) {
            return true;
        }
        for (String h : HOSTS) {
            if (host.equals(h)) {
                if (h.startsWith("play.")) {
                    return path != null && path.startsWith("/assets/");
                }
                return true;
            }
        }
        return false;
    }

    private static boolean isContentAddressedBundle(String url) {
        try {
            String path = Uri.parse(url).getPath();
            if (path == null || !path.contains("/resources/")) {
                return false;
            }
            int slash = path.lastIndexOf('/');
            String name = path.substring(slash + 1);
            if (!name.endsWith(".bundle")) {
                return false;
            }
            String base = name.substring(0, name.length() - 7);
            if (base.length() != 32) {
                return false;
            }
            for (int i = 0; i < base.length(); i++) {
                char c = base.charAt(i);
                boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
                if (!hex) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean hasSetCookie(HttpURLConnection conn) {
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Set-Cookie")) {
                return e.getValue() != null && !e.getValue().isEmpty();
            }
        }
        return false;
    }

    private static Map<String, String> replayHeaders(HttpURLConnection conn) {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<String, List<String>> e : conn.getHeaderFields().entrySet()) {
            String name = e.getKey();
            if (name == null || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            String lower = name.toLowerCase(Locale.US);
            boolean keep = false;
            for (String replay : REPLAY_HEADERS) {
                if (replay.equals(lower)) {
                    keep = true;
                    break;
                }
            }
            if (!keep) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            for (String v : e.getValue()) {
                if (v == null) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(", ");
                }
                sb.append(v);
            }
            if (sb.length() > 0) {
                out.put(name, sb.toString());
            }
        }
        return out;
    }

    private static void splitContentType(String contentType, Fetched f) {
        f.mime = "application/octet-stream";
        f.charset = null;
        if (contentType == null || contentType.trim().isEmpty()) {
            return;
        }
        String[] parts = contentType.split(";");
        if (parts.length > 0 && !parts[0].trim().isEmpty()) {
            f.mime = parts[0].trim();
        }
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.toLowerCase(Locale.US).startsWith("charset=")) {
                f.charset = p.substring(8).trim().replace("\"", "");
            }
        }
    }

    private static boolean varyOk(String vary) {
        if (vary == null || vary.trim().isEmpty()) {
            return true;
        }
        for (String part : vary.split(",")) {
            String v = part.trim().toLowerCase(Locale.US);
            if (v.isEmpty() || v.equals("accept-encoding") || v.equals("origin")) {
                continue;
            }
            return false;
        }
        return true;
    }

    private static String headerValue(Map<String, String> headers, String name) {
        if (headers == null) {
            return null;
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean hasDirective(String cacheControl, String name) {
        if (cacheControl == null) {
            return false;
        }
        for (String part : cacheControl.split(",")) {
            String v = part.trim().toLowerCase(Locale.US);
            int eq = v.indexOf('=');
            if (eq >= 0) {
                v = v.substring(0, eq).trim();
            }
            if (v.equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static long expiresAt(String cacheControl, String expiresHeader, long now) {
        long maxAge = -1;
        if (cacheControl != null) {
            for (String part : cacheControl.split(",")) {
                String v = part.trim().toLowerCase(Locale.US);
                int eq = v.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String k = v.substring(0, eq).trim();
                if (!k.equals("max-age") && !k.equals("s-maxage")) {
                    continue;
                }
                try {
                    long secs = Long.parseLong(v.substring(eq + 1).trim().replace("\"", ""));
                    if (secs > maxAge) {
                        maxAge = secs;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
        }
        if (maxAge >= 0) {
            return now + maxAge * 1000L;
        }
        if (expiresHeader != null) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                fmt.setTimeZone(TimeZone.getTimeZone("GMT"));
                return fmt.parse(expiresHeader.trim()).getTime();
            } catch (ParseException ignored) {
            }
        }
        return 0;
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[(int) Math.min(file.length(), 1 << 20)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n < 0) {
                    break;
                }
                off += n;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        }
    }

    private static String sha1(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(40);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(value.hashCode());
        }
    }

    private static final class Entry {
        String url;
        String mime;
        String charset;
        String etag;
        String lastModified;
        long expiresAt;
        boolean mustRevalidate;
        Map<String, String> headers;
        File data;
    }

    private static final class Fetched {
        String url;
        int code;
        String reason;
        String mime;
        String charset;
        Map<String, String> headers;
        File temp;
        long size;
        boolean cacheable;
        boolean notModified;
        String etag;
        String lastModified;
        String cacheControl;
        String expiresHeader;
        long expiresAt;
        boolean mustRevalidate;
    }

    private static final class DeleteOnClose extends FilterInputStream {
        private final File file;

        DeleteOnClose(InputStream in, File file) {
            super(in);
            this.file = file;
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                file.delete();
            }
        }
    }
}
