import json
import sys
import time
import urllib.request

import websocket

PORT = 9224


def main():
    seconds = float(sys.argv[1]) if len(sys.argv) > 1 else 40
    reload_page = "--reload" in sys.argv
    with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/json/list", timeout=5) as r:
        targets = json.load(r)
    pages = [t for t in targets if t.get("type") == "page"]
    if not pages:
        print("no page target")
        return 1
    ws = websocket.create_connection(pages[0]["webSocketDebuggerUrl"], timeout=15,
                                     suppress_origin=True)
    mid = [0]

    def send(method, params=None):
        mid[0] += 1
        ws.send(json.dumps({"id": mid[0], "method": method, "params": params or {}}))

    send("Network.enable")
    send("Page.enable")
    if reload_page:
        send("Page.reload", {"ignoreCache": False})

    responses = {}
    finished = {}
    served = set()
    end = time.time() + seconds
    ws.settimeout(0.5)
    while time.time() < end:
        try:
            msg = json.loads(ws.recv())
        except Exception:
            continue
        m = msg.get("method")
        p = msg.get("params", {})
        if m == "Network.requestServedFromCache":
            served.add(p.get("requestId"))
        elif m == "Network.responseReceived":
            rid = p.get("requestId")
            r = p.get("response", {})
            h = {k.lower(): v for k, v in (r.get("headers") or {}).items()}
            responses[rid] = {
                "url": r.get("url"),
                "status": r.get("status"),
                "mime": r.get("mimeType"),
                "type": p.get("type"),
                "cache": h.get("cache-control"),
                "etag": h.get("etag"),
                "lm": h.get("last-modified"),
                "expires": h.get("expires"),
                "len": h.get("content-length"),
                "disk": r.get("fromDiskCache"),
                "sw": r.get("fromServiceWorker"),
                "xcache": h.get("x-cache") or h.get("cf-cache-status"),
            }
        elif m == "Network.loadingFinished":
            rid = p.get("requestId")
            if rid in responses:
                responses[rid]["bytes"] = p.get("encodedDataLength")

    rows = []
    for rid, r in responses.items():
        if not r.get("url") or not r["url"].startswith("http"):
            continue
        rows.append(r)
    rows.sort(key=lambda x: -(x.get("bytes") or 0))
    total = sum((x.get("bytes") or 0) for x in rows)
    print(f"requests={len(rows)} totalBytes={total} cached={len(served)}")
    print(f"{'bytes':>10} {'status':>6} {'disk':>5} {'sw':>4}  cc/etag/mime/url")
    for r in rows[:60]:
        print(f"{r.get('bytes') or 0:>10} {r.get('status') or 0:>6} {str(bool(r.get('disk'))):>5} "
              f"{str(bool(r.get('sw'))):>4}  {r.get('cache') or '-'} | {r.get('etag') or '-'} | "
              f"{r.get('mime')} | {r.get('url')[:130]}")
    print("servedFromCache ids:", len(served))
    return 0


if __name__ == "__main__":
    sys.exit(main())
