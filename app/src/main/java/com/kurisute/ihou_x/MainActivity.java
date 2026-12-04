package com.kurisute.ihou_x;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Message;
import android.os.SystemClock;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {

    private static final String PREFS = "dmm_shell";
    private static final String DEFAULT_URL = "https://play.games.dmm.co.jp/game/charsapple_x_879635";
    // The game's stage is a fixed 1136x640 frame inside the page; matching the
    // virtual viewport to it makes the cropped iframe fill without margins.
    private static final int VIEWPORT_WIDTH = 1136;

    private SharedPreferences prefs;
    private StageView stage;
    private WebView webView;
    private AssetCache assetCache;
    private Dialog popupDialog;
    private WebView popupWebView;
    private StageView popupStageView;
    private AlertDialog settingsDialog;
    private AlertDialog netErrorDialog;
    private ShellClient mainClient;

    private String gameUrl;
    private String selector;
    private float aspect;
    private boolean cropEnabled;
    private boolean cropAll;
    private boolean autoCrop;
    private boolean docStartSupported;
    private String desktopUa;
    private String chromeVersion = "131.0.0.0";
    private String shellJs = "";
    private volatile String configJson = "{}";
    private long lastBackAt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        gameUrl = prefs.getString("url", DEFAULT_URL);
        aspect = prefs.getFloat("aspect", 16f / 9f);
        cropEnabled = prefs.getBoolean("crop", true);
        cropAll = prefs.getBoolean("cropAll", false);
        autoCrop = prefs.getBoolean("autoCrop", true);
        selector = prefs.getString("selector", "");

        desktopUa = buildDesktopUa();
        shellJs = readAsset("shell.js");
        docStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT);
        assetCache = new AssetCache(this);
        new Thread(assetCache::init, "asset-cache-init").start();

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            getWindow().getAttributes().layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        setImmersive(getWindow());
        WebView.setWebContentsDebuggingEnabled(true);

        stage = new StageView(this);
        stage.setAspect(aspect);
        applyPageMode(gameUrl);
        stage.setOnLongClickListener(v -> {
            showSettings();
            return true;
        });
        setContentView(stage);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        stage.box.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        configureWebView(webView, false);
        webView.addJavascriptInterface(new ConfigBridge(), "__dmmShellNative");
        updateConfigJson();
        installDocumentStart(webView);
        webView.loadUrl(normalizeUrl(gameUrl));

        if (!prefs.getBoolean("hintShown", false)) {
            prefs.edit().putBoolean("hintShown", true).apply();
            Toast.makeText(this, "长按画面两侧黑边（或双指长按画面）打开设置", Toast.LENGTH_LONG).show();
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return "";
        }
    }

    private String buildDesktopUa() {
        String def = "";
        try {
            def = WebSettings.getDefaultUserAgent(this);
        } catch (Exception ignored) {
        }
        Matcher m = Pattern.compile("Chrome/([0-9.]+)").matcher(def);
        if (m.find()) {
            chromeVersion = m.group(1);
        }
        return "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                + "(KHTML, like Gecko) Chrome/" + chromeVersion + " Safari/537.36";
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private void configureWebView(WebView wv, boolean isPopup) {
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setSupportMultipleWindows(!isPopup);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setGeolocationEnabled(false);
        if (desktopUa != null && !desktopUa.isEmpty()) {
            s.setUserAgentString(desktopUa);
        }

        wv.setBackgroundColor(Color.BLACK);
        wv.setOverScrollMode(View.OVER_SCROLL_NEVER);
        wv.setVerticalScrollBarEnabled(false);
        wv.setHorizontalScrollBarEnabled(false);
        ShellClient client = new ShellClient(isPopup);
        if (!isPopup) {
            mainClient = client;
        }
        wv.setWebViewClient(client);
        wv.setWebChromeClient(new ShellChrome(isPopup));

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(wv, true);
    }

    private void installDocumentStart(WebView wv) {
        if (!docStartSupported || shellJs.isEmpty()) {
            return;
        }
        try {
            WebViewCompat.addDocumentStartJavaScript(wv, shellJs, Collections.singleton("*"));
        } catch (Exception ignored) {
        }
    }

    public class ConfigBridge {
        @JavascriptInterface
        public String getConfig() {
            return configJson;
        }

        @JavascriptInterface
        public String getCacheStats() {
            return assetCache == null ? "{}" : assetCache.statsJson();
        }
    }

    private void updateConfigJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("host", hostOf(gameUrl));
            o.put("crop", cropEnabled);
            o.put("cropAll", cropAll);
            o.put("selector", selector == null ? "" : selector);
            o.put("vpWidth", VIEWPORT_WIDTH);
            o.put("chromeVer", chromeVersion);
            o.put("cropDelayMs", 2500);
            o.put("dpr", computeDpr());
            o.put("auto", autoCrop);
            configJson = o.toString();
        } catch (Exception e) {
            configJson = "{}";
        }
    }

    private double computeDpr() {
        DisplayMetrics dm = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        int shortSide = Math.min(dm.widthPixels, dm.heightPixels);
        int longSide = Math.max(dm.widthPixels, dm.heightPixels);
        int boxW = Math.round(shortSide * aspect);
        if (boxW > longSide) {
            boxW = longSide;
        }
        double dpr = boxW / (double) VIEWPORT_WIDTH;
        if (dpr < 0.5) {
            dpr = 0.5;
        }
        if (dpr > 4.0) {
            dpr = 4.0;
        }
        return Math.round(dpr * 1000.0) / 1000.0;
    }

    private static String normalizeUrl(String value) {
        if (value == null) {
            return DEFAULT_URL;
        }
        String url = value.trim();
        if (url.isEmpty()) {
            return DEFAULT_URL;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }
        return url;
    }

    private static String hostOf(String url) {
        try {
            String host = Uri.parse(normalizeUrl(url)).getHost();
            return host == null ? "" : host;
        } catch (Exception e) {
            return "";
        }
    }

    private static boolean isLoginPage(String url) {
        String host = hostOf(url).toLowerCase(Locale.US);
        // Support articles open from the login form are plain portrait pages too.
        return host.equals("accounts.dmm.co.jp")
                || host.equals("accounts.dmm.com")
                || host.equals("support.fanza.jp")
                || host.endsWith(".accounts.dmm.co.jp");
    }

    // Login lives on the accounts host and is a portrait form; the game itself
    // is a 16:9 landscape stage. Flip per navigated page instead of locking the
    // whole activity. DMM hands the game over via window.open after login, so
    // the visible popup owns the mode while it is showing; the hidden main
    // WebView may still be sitting on the login page and must not fight it.
    private void applyPageMode(String url) {
        applyPageMode(url, false);
    }

    private void applyPageMode(String url, boolean fromPopup) {
        if (url == null || url.isEmpty() || url.startsWith("about:")
                || url.startsWith("data:") || url.startsWith("javascript:")) {
            return;
        }
        if (popupDialog != null && popupDialog.isShowing() && !fromPopup) {
            return;
        }
        boolean login = isLoginPage(url);
        if (stage != null) {
            stage.setFill(login);
        }
        if (popupStageView != null) {
            popupStageView.setFill(login);
        }
        int want = login
                ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
        if (getRequestedOrientation() != want) {
            setRequestedOrientation(want);
        }
    }

    // The Unity document is an iframe inside the play page, so a dead network
    // route shows as a silent black stage. Explain it instead of leaving the
    // user guessing, and give them one tap to retry after switching routes.
    private void showNetError() {
        if (isFinishing() || (popupDialog != null && popupDialog.isShowing())) {
            return;
        }
        if (netErrorDialog != null && netErrorDialog.isShowing()) {
            return;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("无法连接游戏服务器")
                .setMessage("游戏资源线路的连接被重置，通常是加速器节点不通。\n请切换加速器线路或模式后点「重试」。")
                .setPositiveButton("重试", (d, which) -> {
                    if (mainClient != null) {
                        mainClient.resetRetries();
                    }
                    if (webView != null) {
                        webView.reload();
                    }
                })
                .setNegativeButton("关闭", null)
                .create();
        dialog.setOnDismissListener(d -> netErrorDialog = null);
        netErrorDialog = dialog;
        dialog.show();
    }

    private void dismissNetError() {
        if (netErrorDialog != null && netErrorDialog.isShowing()) {
            netErrorDialog.dismiss();
        }
        netErrorDialog = null;
    }

    private class ShellClient extends WebViewClient {
        private final boolean isPopup;
        private long retryWindowStart;
        private int retryCount;
        private boolean noticeShown;

        ShellClient(boolean isPopup) {
            this.isPopup = isPopup;
        }

        void resetRetries() {
            retryWindowStart = 0;
            retryCount = 0;
            noticeShown = false;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            String scheme = uri.getScheme();
            if (scheme == null) {
                return false;
            }
            scheme = scheme.toLowerCase(Locale.US);
            if (scheme.equals("http") || scheme.equals("https")) {
                return false;
            }
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) {
            }
            return true;
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            AssetCache cache = assetCache;
            return cache == null ? null : cache.handle(view, request);
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            if (url != null) {
                applyPageMode(url, isPopup);
            }
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (!isPopup && url != null && url.contains("not-available-in-your-region")) {
                Toast.makeText(MainActivity.this,
                        "DMM 地区限制：手机需要日本线路（系统 VPN）", Toast.LENGTH_LONG).show();
            }
            if (!docStartSupported && !shellJs.isEmpty()) {
                view.evaluateJavascript(shellJs, null);
            }
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (isFinishing()) {
                return;
            }
            if (request.isForMainFrame()) {
                Toast.makeText(MainActivity.this,
                        "加载失败：" + error.getDescription(), Toast.LENGTH_SHORT).show();
                return;
            }
            // The Unity game document is the one request whose silent failure
            // leaves the stage black; retry the page before giving up.
            if (error.getErrorCode() == -3) {
                return;
            }
            Uri uri = request.getUrl();
            String host = uri == null || uri.getHost() == null
                    ? "" : uri.getHost().toLowerCase(Locale.US);
            String path = uri == null || uri.getPath() == null
                    ? "" : uri.getPath().toLowerCase(Locale.US);
            if (!host.endsWith(".cloudfront.net") || !path.endsWith(".html")) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            if (retryWindowStart == 0 || now - retryWindowStart > 90_000) {
                retryWindowStart = now;
                retryCount = 0;
                noticeShown = false;
            }
            if (retryCount >= 3) {
                if (!isPopup && !noticeShown) {
                    noticeShown = true;
                    showNetError();
                }
                return;
            }
            retryCount++;
            Toast.makeText(MainActivity.this,
                    "游戏加载中断，正在自动重试（" + retryCount + "/3）", Toast.LENGTH_SHORT).show();
            long delay = 2500L * retryCount;
            view.postDelayed(() -> {
                if (!isFinishing()) {
                    view.reload();
                }
            }, delay);
        }
    }

    private class ShellChrome extends WebChromeClient {
        private final boolean isPopup;

        ShellChrome(boolean isPopup) {
            this.isPopup = isPopup;
        }

        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            if (isPopup || resultMsg == null) {
                return false;
            }
            openPopup(resultMsg);
            return true;
        }

        @Override
        public void onCloseWindow(WebView window) {
            if (popupDialog != null && popupDialog.isShowing()) {
                popupDialog.dismiss();
            }
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            request.deny();
        }
    }

    private void openPopup(Message resultMsg) {
        if (popupDialog != null && popupDialog.isShowing()) {
            return;
        }
        dismissNetError();

        StageView popupStage = new StageView(this);
        popupStage.setAspect(aspect);
        popupStage.setFill(true);
        popupStage.setOnLongClickListener(v -> {
            showSettings();
            return true;
        });

        WebView popup = new WebView(this);
        popup.setBackgroundColor(Color.BLACK);
        popupStage.box.addView(popup, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        configureWebView(popup, true);
        popup.addJavascriptInterface(new ConfigBridge(), "__dmmShellNative");
        installDocumentStart(popup);

        TextView close = new TextView(this);
        close.setText("×");
        close.setTextColor(0xCCFFFFFF);
        close.setTextSize(22);
        close.setGravity(Gravity.CENTER);
        close.setBackgroundColor(0x66000000);
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(44), dp(44));
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.topMargin = dp(6);
        closeLp.rightMargin = dp(6);
        popupStage.addView(close, closeLp);

        popupStageView = popupStage;
        popupWebView = popup;
        final Dialog dialog = new Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        popupDialog = dialog;
        dialog.setContentView(popupStage);
        dialog.setCancelable(false);
        dialog.setOnDismissListener(d -> {
            if (popupDialog == d) {
                popupDialog = null;
                popupStageView = null;
                if (popupWebView != null) {
                    popupWebView.destroy();
                    popupWebView = null;
                }
                if (webView != null && !isFinishing()) {
                    applyPageMode(webView.getUrl());
                    webView.reload();
                }
            }
        });
        close.setOnClickListener(v -> dialog.dismiss());
        dialog.show();

        Window popupWindow = dialog.getWindow();
        if (popupWindow != null) {
            popupWindow.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            setImmersive(popupWindow);
        }

        WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
        transport.setWebView(popup);
        resultMsg.sendToTarget();
    }

    private void setImmersive(Window window) {
        if (window == null) {
            return;
        }
        // getInsetsController() dereferences the decor view, which does not
        // exist yet when this is called from onCreate before setContentView.
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
        window.setStatusBarColor(Color.BLACK);
        window.setNavigationBarColor(Color.BLACK);
    }

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            return;
        }

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(8), pad, dp(4));

        EditText urlInput = new EditText(this);
        urlInput.setSingleLine(true);
        urlInput.setText(gameUrl);
        urlInput.setHint("https://play.games.dmm.co.jp/game/...");
        urlInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        root.addView(label("游戏入口 URL"), matchWrap());
        root.addView(urlInput, matchWrap());

        EditText aspectInput = new EditText(this);
        aspectInput.setSingleLine(true);
        aspectInput.setText(String.format(Locale.US, "%.4f", aspect));
        aspectInput.setHint("16:9 = 1.7778");
        aspectInput.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        root.addView(label("画面比例（宽 ÷ 高）"), matchWrap());
        root.addView(aspectInput, matchWrap());

        LinearLayout presets = new LinearLayout(this);
        presets.setOrientation(LinearLayout.HORIZONTAL);
        String[][] presetValues = {
                {"16:9", "1.7778"},
                {"16:10", "1.6"},
                {"4:3", "1.3333"},
                {"3:2", "1.5"}
        };
        for (String[] preset : presetValues) {
            Button button = new Button(this);
            button.setText(preset[0]);
            button.setTextSize(12);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setPadding(dp(6), 0, dp(6), 0);
            final String value = preset[1];
            button.setOnClickListener(v -> aspectInput.setText(value));
            presets.addView(button, new LinearLayout.LayoutParams(0, dp(40), 1f));
        }
        root.addView(presets, matchWrap());

        CheckBox cropBox = new CheckBox(this);
        cropBox.setText("只显示游戏画面（裁剪页面其它内容）");
        cropBox.setChecked(cropEnabled);
        root.addView(cropBox, matchWrap());

        CheckBox allBox = new CheckBox(this);
        allBox.setText("所有页面都尝试裁剪（游戏不在 play 页时勾选）");
        allBox.setChecked(cropAll);
        root.addView(allBox, matchWrap());

        CheckBox autoBox = new CheckBox(this);
        autoBox.setText("自动裁剪（等登录/加载结束后再裁）");
        autoBox.setChecked(autoCrop);
        root.addView(autoBox, matchWrap());

        Button clearCacheButton = new Button(this);
        clearCacheButton.setText("清理本地游戏资源缓存");
        clearCacheButton.setOnClickListener(v -> {
            clearCacheButton.setEnabled(false);
            clearCacheButton.setText("正在清理…");
            new Thread(() -> {
                long freed = assetCache == null ? 0 : assetCache.clear();
                runOnUiThread(() -> {
                    clearCacheButton.setEnabled(true);
                    clearCacheButton.setText("清理本地游戏资源缓存");
                    Toast.makeText(MainActivity.this,
                            "已清理 " + humanBytes(freed), Toast.LENGTH_SHORT).show();
                });
            }, "asset-cache-clear").start();
        });
        root.addView(clearCacheButton, matchWrap());

        EditText selectorInput = new EditText(this);
        selectorInput.setSingleLine(true);
        selectorInput.setText(selector);
        selectorInput.setHint("留空自动识别");
        selectorInput.setInputType(InputType.TYPE_CLASS_TEXT);
        root.addView(label("高级：游戏容器 CSS 选择器"), matchWrap());
        root.addView(selectorInput, matchWrap());

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("设置");
        builder.setView(scroll);
        builder.setPositiveButton("保存并重载", (dialog, which) -> {
            String newUrl = normalizeUrl(urlInput.getText().toString());
            float newAspect;
            try {
                newAspect = Float.parseFloat(aspectInput.getText().toString().trim());
            } catch (Exception e) {
                newAspect = 16f / 9f;
            }
            if (newAspect < 0.5f || newAspect > 4f) {
                newAspect = 16f / 9f;
            }
            gameUrl = newUrl;
            aspect = newAspect;
            cropEnabled = cropBox.isChecked();
            cropAll = allBox.isChecked();
            autoCrop = autoBox.isChecked();
            selector = selectorInput.getText().toString().trim();

            prefs.edit()
                    .putString("url", gameUrl)
                    .putFloat("aspect", aspect)
                    .putBoolean("crop", cropEnabled)
                    .putBoolean("cropAll", cropAll)
                    .putBoolean("autoCrop", autoCrop)
                    .putString("selector", selector)
                    .apply();

            stage.setAspect(aspect);
            updateConfigJson();
            if (webView != null) {
                webView.loadUrl(gameUrl);
            }
        });
        builder.setNegativeButton("取消", null);
        builder.setNeutralButton("立即裁剪", (dialog, which) -> {
            if (webView != null) {
                webView.evaluateJavascript(
                        "window.__dmmShellCropNow&&window.__dmmShellCropNow()", null);
            }
        });
        settingsDialog = builder.create();
        settingsDialog.setOnDismissListener(d -> settingsDialog = null);
        settingsDialog.show();
    }

    private TextView label(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setPadding(0, dp(8), 0, dp(2));
        return tv;
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static String humanBytes(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0);
        }
        if (bytes >= 1024L * 1024) {
            return String.format(Locale.US, "%.1f MB", bytes / 1048576.0);
        }
        if (bytes >= 1024L) {
            return String.format(Locale.US, "%.0f KB", bytes / 1024.0);
        }
        return bytes + " B";
    }

    @Override
    protected void onResume() {
        super.onResume();
        setImmersive(getWindow());
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) {
            webView.onPause();
        }
        CookieManager.getInstance().flush();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            setImmersive(getWindow());
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        setImmersive(getWindow());
        updateConfigJson();
    }

    @Override
    public void onBackPressed() {
        if (popupDialog != null && popupDialog.isShowing()) {
            popupDialog.dismiss();
            return;
        }
        if (settingsDialog != null && settingsDialog.isShowing()) {
            settingsDialog.dismiss();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackAt < 2000) {
            finish();
            return;
        }
        lastBackAt = now;
        Toast.makeText(this, "再按一次返回退出", Toast.LENGTH_SHORT).show();
    }

    @Override
    protected void onDestroy() {
        if (settingsDialog != null) {
            settingsDialog.dismiss();
            settingsDialog = null;
        }
        if (popupDialog != null) {
            Dialog dialog = popupDialog;
            popupDialog = null;
            dialog.dismiss();
        }
        if (popupWebView != null) {
            popupWebView.destroy();
            popupWebView = null;
        }
        if (webView != null) {
            if (webView.getParent() instanceof FrameLayout) {
                ((FrameLayout) webView.getParent()).removeView(webView);
            }
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }
}
