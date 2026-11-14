import json
import time
import urllib.request

import websocket

PORT = 9224

TOP_PROBE = r"""(() => {
  const f = document.getElementById('game_frame');
  const r = f ? f.getBoundingClientRect() : null;
  const s = f ? getComputedStyle(f) : null;
  return {
    url: location.href,
    vw: innerWidth, vh: innerHeight, dpr: devicePixelRatio,
    vv: visualViewport ? [visualViewport.width, visualViewport.height, visualViewport.scale] : null,
    html: document.documentElement.clientWidth + 'x' + document.documentElement.clientHeight,
    rect: r ? [Math.round(r.x), Math.round(r.y), Math.round(r.width), Math.round(r.height)] : null,
    css: s ? { position: s.position, width: s.width, height: s.height, left: s.left, top: s.top, zIndex: s.zIndex } : null,
    inline: f ? f.getAttribute('style') : null
  };
})()"""

FRAME_PROBE = r"""(() => {
  const d = window.__dmmShellDiag ? window.__dmmShellDiag() : null;
  const m = document.querySelector('meta[name=viewport]');
  return {
    url: location.href, title: document.title,
    vw: innerWidth, vh: innerHeight, dpr: devicePixelRatio,
    vv: visualViewport ? [visualViewport.width, visualViewport.height, visualViewport.scale] : null,
    html: document.documentElement.clientWidth + 'x' + document.documentElement.clientHeight,
    meta: m ? m.content : null,
    shell: window.__dmmShellStarted === true,
    diag: d ? { busy: d.busy, stage: d.stage, records: d.records, cfgDpr: d.cfg && d.cfg.dpr } : null,
    canvases: [...document.querySelectorAll('canvas')].map(c => ({
      w: c.width, h: c.height,
      cw: Math.round(c.getBoundingClientRect().width), ch: Math.round(c.getBoundingClientRect().height)
    })),
    body: (() => { const r = document.body.getBoundingClientRect(); return [Math.round(r.width), Math.round(r.height)]; })()
  };
})()"""


def main():
    with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/json/list", timeout=5) as r:
        targets = json.load(r)
    pages = [t for t in targets if t.get("type") == "page"]
    ws = websocket.create_connection(pages[0]["webSocketDebuggerUrl"], timeout=10,
                                     suppress_origin=True)

    next_id = [1]
    pending = {}

    def send(method, params=None):
        mid = next_id[0]
        next_id[0] += 1
        ws.send(json.dumps({"id": mid, "method": method, "params": params or {}}))
        deadline = time.time() + 15
        while time.time() < deadline:
            msg = json.loads(ws.recv())
            if "id" in msg and msg["id"] == mid:
                return msg.get("result", {})
            key = (msg.get("method"), msg.get("params", {}).get("executionContextId"))
        return {}

    contexts = []

    def pump(seconds=1.5):
        end = time.time() + seconds
        ws.settimeout(0.3)
        while time.time() < end:
            try:
                msg = json.loads(ws.recv())
            except Exception:
                continue
            if msg.get("method") == "Runtime.executionContextCreated":
                contexts.append(msg["params"]["context"])

    enable_id = next_id[0]
    next_id[0] += 1
    ws.send(json.dumps({"id": enable_id, "method": "Runtime.enable"}))
    pump(2.0)
    ws.settimeout(10)

    frames = send("Page.getFrameTree").get("frameTree", {})
    frame_urls = {}
    stack = [frames]
    while stack:
        node = stack.pop()
        f = node.get("frame", {})
        frame_urls[f.get("id")] = f.get("url")
        stack.extend(node.get("childFrames", []) or [])

    print("CONTEXTS")
    for c in contexts:
        aux = c.get("auxData", {})
        print(json.dumps({
            "id": c.get("id"),
            "origin": c.get("origin"),
            "name": c.get("name"),
            "isDefault": aux.get("isDefault"),
            "frame": (frame_urls.get(aux.get("frameId"), "") or "")[:100],
        }, ensure_ascii=False))

    print("\nTOP")
    r = send("Runtime.evaluate", {"expression": TOP_PROBE, "returnByValue": True})
    print(json.dumps(r.get("result", {}).get("value"), ensure_ascii=False, indent=1))

    for c in contexts:
        aux = c.get("auxData", {})
        if not aux.get("isDefault"):
            continue
        url = frame_urls.get(aux.get("frameId"), "") or c.get("origin", "")
        if "osapi" not in url and "games" not in (c.get("origin") or ""):
            continue
        print("\nFRAME", c.get("id"), url[:110])
        r = send("Runtime.evaluate", {
            "expression": FRAME_PROBE, "returnByValue": True,
            "contextId": c.get("id"),
        })
        if "exceptionDetails" in r:
            print("EXC", json.dumps(r["exceptionDetails"], ensure_ascii=False)[:500])
        else:
            print(json.dumps(r.get("result", {}).get("value"), ensure_ascii=False, indent=1))
    ws.close()


if __name__ == "__main__":
    main()
