"""Fixed, ephemeral browser fixtures. No remote evaluation, uploads, secrets or persistent logs."""
import argparse
import ipaddress
import json
import re
import secrets
import socket
import threading
import time
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote, urlsplit


PAGE = """<!doctype html><meta charset=utf-8>
<meta name=viewport content="width=device-width,initial-scale=1">
<title>DroidPod fixture</title>
<style>
body { margin:8px; font:16px sans-serif }
main { display:grid; grid-template-columns:repeat(3,1fr); gap:6px }
button,a,input { font:inherit; min-width:0; text-align:center; padding:8px 0; background:#eee }
input { width:100%; box-sizing:border-box }
img { width:64px; height:30px }
#fixed { position:fixed; bottom:0; left:0; width:100%; background:#fd5 }
</style>
<main>
<input id=field placeholder=Form autocomplete=off>
<button id=push>SPA</button><a id=next href=next>Page 2</a>
<button id=al>Alert</button><button id=co>Confirm</button><button id=pr>Prompt</button>
<input id=file type=file multiple accept="image/*">
<a id=blank href=popup target=_blank rel=opener>Popup</a>
<button id=wo>Open</button><button id=burst>Popups</button>
<a id=dl href=dl download="__NAME__">Download</a>
<a id=tel href="tel:0000">Phone</a>
<a id=mail href="mailto:test@example.invalid">Mail</a>
<a id=intent href="intent://x/#Intent;scheme=dptest;package=invalid.example.app;S.browser_fallback_url=__FALLBACK__;end">Fallback</a>
<a id=image href=next><img src=img></a>
<button id=fs>Fullscreen</button>
<a id=slow href=hang>Slow</a>
<a id=redirect href=redirect>Redirect</a>
<a id=kakao href="kakaotalk://launch">Kakao</a>
<a id=empty href="intent:#Intent;scheme=kakaotalk;package=invalid.example.app;S.browser_fallback_url=__FALLBACK__;end">Empty</a>
<a id=sdk href="intent:kakaotalk://launch#Intent;package=invalid.example.app;S.browser_fallback_url=__FALLBACK__;end">SDK</a>
<a id=isp href="ispmobile://TID=123">ISP</a>
<a id=ispfallback href="intent://TID=123#Intent;scheme=ispmobile;package=invalid.example.app;S.browser_fallback_url=__FALLBACK__;end">ISP fallback</a>
<iframe id=frame src="__FRAME__" style="width:100%;height:44px;border:0"></iframe>
<button id=repeat>Repeat</button>
<a id=blob download="unsupported.txt">Blob</a>
<a id=data download="unsupported.txt" href="data:text/plain,fixture">Data</a>
</main>
<button id=fixed>Fixed bottom bar</button>
<div style="height:200vh"></div>
<script>
document.getElementById('blob').href=URL.createObjectURL(new Blob(['fixture'],{type:'text/plain'}));
const iid = Math.random().toString(36).slice(2), field = document.querySelector('#field');
const note = (type, detail={}) => {
  if (document.hidden) return;
  const box = {};
  for (const e of document.querySelectorAll('[id]')) {
    const r=e.getBoundingClientRect(), vv=visualViewport;
    box[e.id]=[(r.x+r.width/2-vv.offsetLeft)/vv.width,(r.y+r.height/2-vv.offsetTop)/vv.height];
  }
  navigator.sendBeacon('report', JSON.stringify({iid, type, box, detail,
    route:location.pathname.split('/').pop(), width:innerWidth, fullscreen:!!document.fullscreenElement,
    focused:document.activeElement===field, length:field.value.length, scroll:scrollY,
    dark:matchMedia('(prefers-color-scheme: dark)').matches}));
};
const click = (id, fn) => document.getElementById(id).onclick=fn;
click('push',()=>{history.pushState({},'', 'spa');document.title='SPA fixture';note('push')});
click('al',()=>{alert('Fixture alert');note('alert')});
click('co',()=>note('confirm',confirm('Fixture confirm')));
click('pr',()=>note('prompt',prompt('Fixture prompt','ok')===null));
click('fs',()=>document.querySelector('main').requestFullscreen());
click('wo',()=>window.open('popup','_blank'));
click('burst',()=>window.open('burst','_blank'));
click('fixed',e=>note('fixed',{x:e.clientX/innerWidth,y:e.clientY/innerHeight}));
click('repeat',()=>{for(let i=0;i<3;i++) alert('Repeat '+i);note('repeated')});
addEventListener('message',e=>{if(e.source===document.querySelector('#frame').contentWindow && e.data==='done') note('frameDone')});
fetch('default');
fetch('explicit',{headers:{'Accept-Language':'fr-FR'}});
addEventListener('load',()=>note('loaded'));
for(const e of ['resize','pageshow','popstate','focus','input','visibilitychange','fullscreenchange'])
  addEventListener(e,()=>note(e),true);
setInterval(()=>note('tick'),350);
note('ready');
</script>"""


class Fixture(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, host, port):
        if not re.fullmatch(r"[A-Za-z0-9.-]+", host):
            raise ValueError("Use a device-reachable IPv4 address or DNS name")
        ip = ipaddress.ip_address(socket.gethostbyname(host))
        if ip.is_loopback or ip.is_unspecified:
            raise ValueError("The phone cannot open loopback or unspecified addresses")
        self.token = secrets.token_hex(6)
        self.name = f"droidpod-{self.token}.csv"
        self.frame = "about:blank"
        self.events = deque(maxlen=200)
        self.lock = threading.Lock()
        super().__init__((str(ip), port), Handler)
        self.base = f"http://{host}:{self.server_port}/{self.token}/"

    def record(self, event):
        with self.lock:
            self.events.append((time.monotonic(), event))

    def since(self, start):
        with self.lock:
            return [event for at, event in self.events if at >= start]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, body=b"", mime="text/html; charset=utf-8", code=200, **headers):
        if isinstance(body, str):
            body = body.encode()
        self.send_response(code)
        self.send_header("Content-Type", mime)
        self.send_header("Cache-Control", "no-store")
        self.send_header("Content-Length", str(len(body)))
        for key, value in headers.items():
            self.send_header(key, value)
        self.end_headers()
        try:
            self.wfile.write(body)
        except (ConnectionResetError, BrokenPipeError):
            pass  # Stop or Back during the slow load.

    def route(self):
        path = urlsplit(self.path).path
        prefix = f"/{self.server.token}/"
        return path[len(prefix):] if path.startswith(prefix) else None

    def do_GET(self):
        route = self.route()
        if route is not None:
            self.server.record({"type": "request", "route": route, "language": self.headers.get("Accept-Language")})
        if route == "burst":
            return self.reply("<title>Fixture popup</title><script>setTimeout(() => window.close(), 250)</script>")
        if route == "frame":
            return self.reply("""<body style="margin:0"><button style="width:100%;height:100%"
                onclick="prompt('Fixture frame');parent.postMessage('done','*')">Frame</button>""")
        if route in ("default", "explicit"):
            return self.reply(code=204)
        if route in ("", "next", "popup", "hang", "fallback", "spa"):
            html = PAGE.replace("__FRAME__", self.server.frame).replace("__NAME__", self.server.name).replace(
                "__FALLBACK__", quote(self.server.base + "fallback", safe=""))
            if route == "hang":
                html += '<img src="slowimg">'
            return self.reply(html)
        if route == "redirect":
            return self.reply(code=302, Location="next")
        if route in ("img", "slowimg"):
            if route == "slowimg":
                time.sleep(16)
            return self.reply('<svg xmlns="http://www.w3.org/2000/svg"><rect width="64" height="30" fill="tomato"/></svg>', "image/svg+xml")
        if route == "dl":
            return self.reply("a,b\n1,2\n", "text/csv", **{"Content-Disposition": f'attachment; filename="{self.server.name}"'})
        self.reply(code=404)

    def do_POST(self):
        try:
            length = int(self.headers.get("Content-Length", 0))
            if self.route() != "report" or not 0 < length <= 8192:
                return self.reply(code=400)
            event = json.loads(self.rfile.read(length))
            if not isinstance(event, dict) or not isinstance(event.get("box"), dict):
                return self.reply(code=400)
            self.server.record(event)
            self.reply(code=204)
        except (ValueError, RecursionError):
            self.reply(code=400)


def options():
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", required=True, help="Device-reachable host name or IPv4 of this computer")
    parser.add_argument("--port", type=int, default=0, help="Listener port (default: ephemeral)")
    return parser


if __name__ == "__main__":
    args = options().parse_args()
    with Fixture(args.host, args.port) as site:
        print(site.base, flush=True)
        site.serve_forever()
