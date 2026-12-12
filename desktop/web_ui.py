"""
Modern HTML5/CSS3 WebView Dashboard for OmniSync Desktop (served locally on 127.0.0.1:45123,
launched in Microsoft Edge --app mode for a native frameless dark UI with zero external dependencies).
"""

from __future__ import annotations

import json
import os
import subprocess
import threading
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

WEB_UI_PORT = 45123

DASHBOARD_HTML = r"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<title>OmniSync Desktop</title>
<style>
  :root {
    --bg: #0b0f14; --card: #131922; --card2: #1a2230; --border: #263142;
    --cyan: #38bdf8; --emerald: #10b981; --red: #f87171; --text: #f0f6fc; --muted: #8b949e;
  }
  * { box-sizing: border-box; font-family: "Segoe UI", system-ui, sans-serif; }
  body { margin: 0; background: var(--bg); color: var(--text); display: flex; flex-direction: column; height: 100vh; }
  header {
    background: var(--card); border-bottom: 1px solid var(--border);
    padding: 14px 20px; display: flex; justify-content: space-between; align-items: center;
  }
  .brand { display: flex; align-items: center; gap: 10px; font-size: 18px; font-weight: 700; }
  .dot { width: 10px; height: 10px; border-radius: 50%; background: var(--emerald); box-shadow: 0 0 8px var(--emerald); }
  .meta { font-size: 12px; color: var(--cyan); }
  .tabs { display: flex; gap: 6px; padding: 10px 20px; background: var(--card); border-bottom: 1px solid var(--border); }
  .tab {
    background: transparent; color: var(--muted); border: 1px solid transparent;
    padding: 8px 16px; border-radius: 10px; cursor: pointer; font-weight: 600; font-size: 13px;
  }
  .tab.active { background: var(--card2); color: var(--cyan); border-color: var(--border); }
  main { flex: 1; overflow-y: auto; padding: 18px 20px; }
  .panel { display: none; flex-direction: column; gap: 14px; }
  .panel.active { display: flex; }
  .card {
    background: var(--card); border: 1px solid var(--border); border-radius: 14px; padding: 14px 16px;
  }
  .card h3 { margin: 0 0 10px; font-size: 13px; color: var(--cyan); text-transform: uppercase; letter-spacing: .5px; }
  .row { display: flex; gap: 8px; flex-wrap: wrap; align-items: center; }
  input[type=text] {
    flex: 1; min-width: 180px; background: var(--bg); color: var(--text); border: 1px solid var(--border);
    border-radius: 10px; padding: 9px 12px; font-size: 13px; outline: none;
  }
  input[type=text]:focus { border-color: var(--cyan); }
  button.btn {
    background: var(--card2); color: var(--text); border: 1px solid var(--border);
    border-radius: 10px; padding: 9px 14px; cursor: pointer; font-size: 13px; font-weight: 600;
  }
  button.btn:hover { border-color: var(--cyan); }
  button.primary { background: var(--cyan); color: #001f2a; border: none; }
  button.green { background: var(--emerald); color: #002216; border: none; }
  button.danger { background: #2b1418; color: var(--red); border-color: #5c232b; }
  .peer {
    display: flex; justify-content: space-between; align-items: center;
    background: var(--card2); border: 1px solid var(--border); border-radius: 10px;
    padding: 10px 12px; margin-bottom: 8px;
  }
  .peer-sub { font-size: 12px; color: var(--muted); }
  .log {
    background: #090d12; border: 1px solid var(--border); border-radius: 10px;
    padding: 10px; font-family: Consolas, monospace; font-size: 12px; height: 280px; overflow-y: auto; white-space: pre-wrap;
  }
</style>
</head>
<body>
<header>
  <div>
    <div class="brand"><span class="dot"></span> OmniSync Desktop</div>
    <div class="meta" id="pcMeta">Loading...</div>
  </div>
  <div class="row">
    <button class="btn" onclick="api('/api/open_received')">📂 Received</button>
    <button class="btn danger" onclick="if(confirm('Quit OmniSync completely?')) api('/api/quit')">⏻ Quit</button>
  </div>
</header>

<div class="tabs">
  <button class="tab active" onclick="showTab(0,this)">📱 Devices</button>
  <button class="tab" onclick="showTab(1,this)">📁 Files</button>
  <button class="tab" onclick="showTab(2,this)">⌨ Remote</button>
  <button class="tab" onclick="showTab(3,this)">📋 Clipboard</button>
  <button class="tab" onclick="showTab(4,this)">📜 Log</button>
</div>

<main>
  <div class="panel active" id="p0">
    <div class="card">
      <h3>Connect PC / Phone</h3>
      <div class="row">
        <button class="btn primary" onclick="discoverNow()">🔍 Scan LAN & Bluetooth</button>
        <input type="text" id="ipInput" placeholder="Enter IP (e.g. 192.168.43.233)"/>
        <button class="btn green" onclick="api('/api/connect',{ip:document.getElementById('ipInput').value})">Connect IP</button>
      </div>
    </div>
    <div class="card">
      <h3>Connected Devices</h3>
      <div id="connectedList"><div class="peer-sub">No devices connected yet.</div></div>
    </div>
    <div class="card">
      <h3>Available LAN & Paired Bluetooth Devices</h3>
      <div id="availList"><div class="peer-sub">Scanning...</div></div>
    </div>
  </div>

  <div class="panel" id="p1">
    <div class="card">
      <h3>High-Speed File Sharing (256 KB Chunks)</h3>
      <div class="row">
        <button class="btn green" onclick="api('/api/pick_send')">📤 Pick & Send File(s)...</button>
        <button class="btn" onclick="api('/api/open_received')">📂 Open Downloads\OmniSync</button>
      </div>
      <p class="peer-sub" style="margin-top:10px">Tip: Right-click any file in Windows Explorer → <b>Send via OmniSync</b>.</p>
    </div>
  </div>

  <div class="panel" id="p2">
    <div class="card">
      <h3>Send Text to Connected Device</h3>
      <div class="row">
        <input type="text" id="txtInput" placeholder="Type text to send..."/>
        <button class="btn primary" onclick="sendTxt()">Send</button>
      </div>
    </div>
    <div class="card">
      <h3>Media, Volume & Brightness</h3>
      <div class="row">
        <button class="btn" onclick="remoteKey('vol_down')">🔉 Vol -</button>
        <button class="btn" onclick="remoteKey('vol_mute')">🔇 Mute</button>
        <button class="btn" onclick="remoteKey('vol_up')">🔊 Vol +</button>
        <button class="btn" onclick="remoteKey('play_pause')">⏯ Play</button>
        <button class="btn" onclick="remoteKey('next_track')">⏭ Next</button>
        <button class="btn" onclick="remoteToggle('bright_down')">🔅 Bright -</button>
        <button class="btn" onclick="remoteToggle('bright_up')">🔆 Bright +</button>
      </div>
    </div>
    <div class="card">
      <h3>Remote Phone Toggles</h3>
      <div class="row">
        <button class="btn" onclick="remoteToggle('hotspot')">📡 Hotspot</button>
        <button class="btn" onclick="remoteToggle('tethering')">🔗 Tether</button>
        <button class="btn" onclick="remoteToggle('mobile_data')">📶 Mobile Data</button>
        <button class="btn" onclick="remoteToggle('bluetooth')">ᛒ Bluetooth</button>
        <button class="btn" onclick="remoteToggle('wifi')">🌐 Wi-Fi</button>
      </div>
    </div>
  </div>

  <div class="panel" id="p3">
    <div class="card">
      <h3>Clipboard Sync</h3>
      <button class="btn primary" onclick="api('/api/send_clip')">📋 Send Current Clipboard Now</button>
      <div id="clipList" style="margin-top:12px"></div>
    </div>
  </div>

  <div class="panel" id="p4">
    <div class="card">
      <h3>Activity Log</h3>
      <div class="log" id="logBox"></div>
    </div>
  </div>
</main>

<script>
function showTab(idx, btn) {
  document.querySelectorAll('.tab').forEach((t,i)=>t.classList.toggle('active', i===idx));
  document.querySelectorAll('.panel').forEach((p,i)=>p.classList.toggle('active', i===idx));
}
async function api(url, body) {
  const r = await fetch(url, body ? {method:'POST', headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)} : {});
  return r.json().catch(()=>({}));
}
function discoverNow(){ api('/api/discover'); }
function sendTxt(){
  const el = document.getElementById('txtInput');
  if(el.value){ api('/api/remote', {type:'key_text', text:el.value}); el.value=''; }
}
function remoteKey(k){ api('/api/remote', {type:'key_event', key:k, action:'tap'}); }
function remoteToggle(f){ api('/api/remote', {type:'remote_toggle', feature:f}); }

async function refresh() {
  try {
    const s = await api('/api/state');
    document.getElementById('pcMeta').textContent = `PC: ${s.pc_name}  •  IP: ${s.ips}  •  TCP :45121`;
    const cl = document.getElementById('connectedList');
    cl.innerHTML = s.connected.length ? s.connected.map(p =>
      `<div class="peer"><div><b>● ${p.name}</b><div class="peer-sub">${p.transport} • group=${p.group}</div></div></div>`
    ).join('') : '<div class="peer-sub">No devices connected yet.</div>';

    const al = document.getElementById('availList');
    const items = [...s.lan_peers.map(p=>`<div class="peer"><div><b>📶 ${p.name}</b><div class="peer-sub">${p.ip}</div></div><button class="btn primary" onclick="api('/api/connect',{ip:'${p.ip}'})">Connect</button></div>`),
                   ...s.bt_peers.map(b=>`<div class="peer"><div><b>ᛒ ${b.name}</b><div class="peer-sub">${b.status}</div></div><span class="peer-sub">Pair/Connect from Phone</span></div>`)];
    al.innerHTML = items.length ? items.join('') : '<div class="peer-sub">No nearby LAN/BT devices found. Click Scan.</div>';

    document.getElementById('clipList').innerHTML = s.clips.map(c=>`<div class="peer"><div class="peer-sub">${c}</div></div>`).join('');
    document.getElementById('logBox').textContent = s.logs.join('\n');
  } catch(e){}
}
discoverNow();
setInterval(refresh, 1500);
refresh();
</script>
</body>
</html>
"""


def get_windows_bt_devices() -> list[dict[str, str]]:
    if os.name != "nt":
        return []
    try:
        ps = "Get-PnpDevice -Class Bluetooth | Where-Object {$_.FriendlyName -and $_.FriendlyName -notlike '*Enumerator*' -and $_.FriendlyName -notlike '*Adapter*' -and $_.FriendlyName -notlike '*Protocol*' -and $_.FriendlyName -notlike '*Service*'} | Select-Object -First 15 FriendlyName, Status | ConvertTo-Json"
        res = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True, timeout=4, creationflags=0x08000000)
        if res.returncode != 0 or not res.stdout.strip():
            return []
        raw = json.loads(res.stdout)
        if isinstance(raw, dict):
            raw = [raw]
        return [{"name": d.get("FriendlyName", "BT"), "status": d.get("Status", "")} for d in raw]
    except Exception:
        return []


def launch_edge_app_window() -> None:
    url = f"http://127.0.0.1:{WEB_UI_PORT}/"
    candidates = [
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
    ]
    for exe in candidates:
        if os.path.exists(exe):
            try:
                subprocess.Popen([exe, f"--app={url}", "--window-size=920,660"], creationflags=0x08000000)
                return
            except Exception:
                pass
    webbrowser.open(url)


def start_web_dashboard(server: Any, device_name: str, get_ips_fn: Any, sha_fn: Any) -> None:
    state: dict[str, Any] = {
        "lan_peers": [],
        "bt_peers": get_windows_bt_devices(),
        "clips": [],
        "logs": [],
    }
    server._web_state = state

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_json(self, obj: Any) -> None:
            raw = json.dumps(obj).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:
            if self.path == "/":
                raw = DASHBOARD_HTML.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
            elif self.path == "/api/state":
                with server._clients_lock:
                    conn = [{"name": m["name"], "transport": m["transport"], "group": m["group"]} for m in server._clients.values()]
                self._send_json({
                    "pc_name": device_name,
                    "ips": ", ".join(get_ips_fn()),
                    "connected": conn,
                    "lan_peers": state["lan_peers"],
                    "bt_peers": state["bt_peers"],
                    "clips": state["clips"][:20],
                    "logs": state["logs"][-80:],
                })
            elif self.path == "/api/discover":
                def _scan() -> None:
                    server.discover_lan_peers()
                    state["bt_peers"] = get_windows_bt_devices()
                threading.Thread(target=_scan, daemon=True).start()
                self._send_json({"ok": True})
            elif self.path == "/api/pick_send":
                server.ui.post("pick_send")
                self._send_json({"ok": True})
            elif self.path == "/api/open_received":
                d = Path.home() / "Downloads" / "OmniSync"
                d.mkdir(parents=True, exist_ok=True)
                os.startfile(str(d))
                self._send_json({"ok": True})
            elif self.path == "/api/send_clip":
                if os.name == "nt":
                    txt = server.clipboard._get_clipboard_text()
                    if txt:
                        server._broadcast_clipboard(txt, sha_fn(txt))
                self._send_json({"ok": True})
            elif self.path == "/api/quit":
                self._send_json({"ok": True})
                threading.Thread(target=lambda: os._exit(0), daemon=True).start()
            else:
                self.send_response(404)
                self.end_headers()

        def do_POST(self) -> None:
            length = int(self.headers.get("Content-Length", "0"))
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            if self.path == "/api/connect":
                ip = body.get("ip", "").strip()
                threading.Thread(target=server.connect_to_ip, args=(ip,), daemon=True).start()
                self._send_json({"ok": True})
            elif self.path == "/api/remote":
                server.send_remote_packet(body)
                self._send_json({"ok": True})
            else:
                self.send_response(404)
                self.end_headers()

    srv = ThreadingHTTPServer(("127.0.0.1", WEB_UI_PORT), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True, name="WebDashboard").start()
