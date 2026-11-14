import json
import sys
import urllib.request

import websocket

PORT = 9224
EXPR = r"""(() => {
  const d = window.__dmmShellDiag ? window.__dmmShellDiag() : null;
  const m = document.querySelector('meta[name=viewport]');
  return {
    url: location.href,
    title: document.title,
    vw: innerWidth, vh: innerHeight, dpr: devicePixelRatio,
    screen: [screen.width, screen.height],
    vv: visualViewport ? [visualViewport.width, visualViewport.height, visualViewport.scale] : null,
    scroll: [document.documentElement.scrollWidth, document.documentElement.scrollHeight],
    meta: m ? m.content : null,
    platform: navigator.platform,
    uaData: navigator.userAgentData ? navigator.userAgentData.platform : null,
    ua: navigator.userAgent,
    diag: d,
    bodyBg: getComputedStyle(document.body).backgroundColor,
    inputs: [...document.querySelectorAll('input')].map(i => i.type),
    dialogs: [...document.querySelectorAll('dialog, [role=dialog], [aria-modal=true]')].map(e => ({
      tag: e.tagName, open: e.open === true,
      display: getComputedStyle(e).display,
      size: [Math.round(e.getBoundingClientRect().width), Math.round(e.getBoundingClientRect().height)]
    }))
  };
})()"""


def main():
    with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/json/list", timeout=5) as r:
        targets = json.load(r)
    pages = [t for t in targets if t.get("type") == "page"]
    if not pages:
        print("no page target")
        return 1
    ws = websocket.create_connection(pages[0]["webSocketDebuggerUrl"], timeout=10,
                                     suppress_origin=True)
    ws.send(json.dumps({
        "id": 1,
        "method": "Runtime.evaluate",
        "params": {"expression": EXPR, "returnByValue": True},
    }))
    while True:
        msg = json.loads(ws.recv())
        if msg.get("id") != 1:
            continue
        res = msg.get("result", {})
        if "exceptionDetails" in res:
            print("EXCEPTION", json.dumps(res["exceptionDetails"], ensure_ascii=False))
            return 1
        print(json.dumps(res.get("result", {}).get("value"), ensure_ascii=False, indent=1))
        return 0


if __name__ == "__main__":
    sys.exit(main())
