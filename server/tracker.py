#!/usr/bin/env python3
"""KEREN Tracker server.

The Android app posts GPS points to this server. A private family page
shows the live location on a map with place name, postcode, exact
coordinates and the recent location history (log). Python standard
library only - no packages to install.

Tokens are read from environment variables (REPORT_TOKEN, VIEW_TOKEN,
STATUS_TOKEN) or from a tokens.txt file next to this script
(mode 600). Tokens never belong in source code.
"""
import json
import os
import sqlite3
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.abspath(__file__))
DB_PATH = os.path.join(BASE, "tracker.db")
TOKENS_PATH = os.path.join(BASE, "tokens.txt")
PORT = int(os.environ.get("TRACKER_PORT", "8095"))

_tokens = {}
if os.path.exists(TOKENS_PATH):
    with open(TOKENS_PATH, encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if "=" in line and not line.startswith("#"):
                k, v = line.split("=", 1)
                _tokens[k.strip()] = v.strip()


def _token(name):
    return os.environ.get(name) or _tokens.get(name, "")


REPORT_TOKEN = _token("REPORT_TOKEN")
VIEW_TOKEN = _token("VIEW_TOKEN")
STATUS_TOKEN = _token("STATUS_TOKEN")  # optional, for /api/status
if not REPORT_TOKEN or not VIEW_TOKEN:
    raise SystemExit(
        "Missing tokens. Copy server/tokens.example.txt to server/tokens.txt "
        "and set REPORT_TOKEN and VIEW_TOKEN to long random values, "
        "or set them as environment variables."
    )

_lock = threading.Lock()
_geo_cache = {}


def db():
    conn = sqlite3.connect(DB_PATH)
    conn.execute(
        "CREATE TABLE IF NOT EXISTS points ("
        "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, lat REAL, lon REAL,"
        " acc REAL, batt REAL, place TEXT, pincode TEXT, display TEXT)"
    )
    conn.execute(
        "CREATE TABLE IF NOT EXISTS zones ("
        "name TEXT PRIMARY KEY, lat REAL, lon REAL, radius_m REAL)"
    )
    conn.execute(
        "CREATE TABLE IF NOT EXISTS events ("
        "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, zone TEXT, kind TEXT)"
    )
    conn.execute(
        "CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT)"
    )
    conn.commit()
    return conn


def haversine_m(lat1, lon1, lat2, lon2):
    import math
    r = 6371000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * r * math.asin(math.sqrt(a))


def zone_state(conn, lat, lon, ts):
    """Return current zone name (or '') and record enter/exit events."""
    zones = conn.execute("SELECT name, lat, lon, radius_m FROM zones").fetchall()
    current = ""
    for name, zlat, zlon, radius in zones:
        if haversine_m(lat, lon, zlat, zlon) <= radius:
            current = name
            break
    row = conn.execute(
        "SELECT value FROM kv WHERE key='current_zone'").fetchone()
    prev = row[0] if row else ""
    if current != prev:
        if prev:
            conn.execute(
                "INSERT INTO events(ts, zone, kind) VALUES(?,?,?)",
                (ts, prev, "exited"))
        if current:
            conn.execute(
                "INSERT INTO events(ts, zone, kind) VALUES(?,?,?)",
                (ts, current, "entered"))
        conn.execute(
            "INSERT INTO kv(key, value) VALUES('current_zone', ?)"
            " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
            (current,))
        conn.commit()
    return current


def reverse_geocode(lat, lon):
    key = (round(lat, 3), round(lon, 3))
    if key in _geo_cache:
        return _geo_cache[key]
    place, pincode, display = "", "", ""
    try:
        url = (
            "https://nominatim.openstreetmap.org/reverse?format=jsonv2"
            f"&lat={lat}&lon={lon}&zoom=16&addressdetails=1"
        )
        req = urllib.request.Request(
            url, headers={"User-Agent": "KEREN-Tracker/1.2 (self-hosted family tracker)"}
        )
        with urllib.request.urlopen(req, timeout=8) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        addr = data.get("address", {})
        pincode = addr.get("postcode", "") or ""
        display = data.get("display_name", "") or ""
        parts = [
            addr.get("road") or addr.get("neighbourhood") or addr.get("suburb") or "",
            addr.get("city") or addr.get("town") or addr.get("village") or addr.get("county") or "",
            addr.get("state") or "",
        ]
        place = ", ".join(p for p in parts if p)
        if not place:
            place = display.split(",")[0] if display else ""
    except Exception:
        pass
    _geo_cache[key] = (place, pincode, display)
    return place, pincode, display


VIEW_HTML = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>KEREN Tracker - Live Location</title>
<style>
*{box-sizing:border-box}
body{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;margin:0;
background:linear-gradient(160deg,#0b1220,#0f172a 55%,#0a1f1c);color:#e2e8f0;min-height:100vh}
.wrap{max-width:680px;margin:0 auto;padding:20px 16px 32px}
header{display:flex;align-items:center;gap:12px;margin:4px 0 16px}
header .pin{width:44px;height:44px;border-radius:12px;background:#16213a;
display:flex;align-items:center;justify-content:center;font-size:24px;
border:1px solid #24365e}
header h1{font-size:21px;margin:0;letter-spacing:.02em}
header p{margin:2px 0 0;color:#94a3b8;font-size:13px}
.card{background:rgba(22,33,58,.92);border:1px solid #24365e;border-radius:16px;
padding:18px;margin-bottom:14px;box-shadow:0 10px 28px rgba(0,0,0,.35)}
.statusline{display:flex;align-items:center;gap:9px;color:#cbd5e1;font-size:14px;font-weight:600}
.live{display:inline-block;width:11px;height:11px;border-radius:50%;background:#34d399;
box-shadow:0 0 0 4px rgba(52,211,153,.18)}
.stale{background:#f59e0b;box-shadow:0 0 0 4px rgba(245,158,11,.18)}
.dead{background:#f87171;box-shadow:0 0 0 4px rgba(248,113,113,.18)}
.place{font-size:27px;font-weight:750;line-height:1.25;margin-top:10px}
.zone{display:inline-block;margin-top:9px;background:rgba(34,211,238,.13);color:#67e8f9;
border:1px solid rgba(34,211,238,.35);padding:4px 11px;border-radius:999px;
font-size:13px;font-weight:700}
.grid{display:grid;grid-template-columns:1fr 1fr;gap:10px;margin-top:14px}
.stat{background:#0e1830;border:1px solid #24365e;border-radius:12px;padding:10px 12px}
.stat .k{color:#94a3b8;font-size:11px;font-weight:700;letter-spacing:.09em;text-transform:uppercase}
.stat .v{font-size:16px;font-weight:650;margin-top:3px;word-break:break-word}
.coords{font-family:ui-monospace,Menlo,Consolas,monospace}
iframe{width:100%;height:340px;border:0;border-radius:12px;display:block;background:#0e1830}
a.btn{display:block;text-align:center;background:linear-gradient(90deg,#0891b2,#059669);
color:#fff;text-decoration:none;padding:14px;border-radius:12px;font-size:16px;
font-weight:700;margin-top:12px}
.trailhead{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
.trailhead h2{font-size:17px;margin:0}
.tbtn{background:#1e2c4d;color:#e2e8f0;border:1px solid #24365e;padding:8px 13px;
border-radius:9px;font-size:13px;font-weight:650;cursor:pointer}
#search{width:100%;margin-top:12px;padding:12px;border-radius:10px;border:1px solid #24365e;
background:#0e1830;color:#e2e8f0;font-size:15px}
.small{color:#94a3b8;font-size:13px;line-height:1.55}
.daysep{color:#67e8f9;font-weight:750;font-size:13px;letter-spacing:.06em;
text-transform:uppercase;padding:16px 0 4px}
details.loc{border-bottom:1px solid #24365e;padding:4px 0}
details.loc summary{cursor:pointer;padding:10px 2px;font-size:15px;list-style:none}
details.loc summary::-webkit-details-marker{display:none}
details.loc summary:before{content:'▸ ';color:#22d3ee;font-weight:700}
details.loc[open] summary:before{content:'▾ '}
.batt{background:rgba(8,145,178,.25);color:#a5f3fc;border-radius:7px;
padding:1px 7px;font-size:12px;font-weight:700;white-space:nowrap}
.locbody{padding:2px 2px 12px 18px;font-size:14px;color:#cbd5e1;line-height:1.7}
.locbody a{color:#67e8f9;font-weight:650;text-decoration:none}
.mapbtn{background:#1e2c4d;color:#e2e8f0;border:1px solid #24365e;padding:7px 12px;
border-radius:8px;font-size:13px;font-weight:650;margin-top:6px;cursor:pointer}
footer{color:#64748b;font-size:12.5px;text-align:center;line-height:1.6;padding-top:4px}
</style></head><body><div class="wrap">
<header><div class="pin">📍</div>
<div><h1>KEREN Tracker</h1><p>Live location &middot; private family page</p></div></header>

<div class="card">
<div class="statusline"><span id="dot" class="live"></span><span id="ago">Loading location...</span></div>
<div class="place" id="place">-</div>
<div><span class="zone" id="zone">-</span></div>
<div class="grid">
<div class="stat"><div class="k">Postcode</div><div class="v" id="pin">-</div></div>
<div class="stat"><div class="k">Battery</div><div class="v" id="batt">-</div></div>
<div class="stat"><div class="k">Coordinates</div><div class="v coords" id="coords">-</div></div>
<div class="stat"><div class="k">Accuracy</div><div class="v" id="acc">-</div></div>
</div>
<p class="small" id="meta" style="margin:12px 0 0"></p>
</div>

<div class="card"><iframe id="map" title="Live location map"></iframe>
<a class="btn" id="gmap" href="#" target="_blank" rel="noopener">Open in Google Maps</a></div>

<div class="card">
<div class="trailhead"><h2>Location history</h2>
<span><button class="tbtn" id="openall">Expand all</button>
<button class="tbtn" id="closeall">Collapse all</button></span></div>
<input id="search" type="search" placeholder="Search by place, postcode or date...">
<p class="small" id="trailcount"></p>
<div id="trail"></div></div>

<footer>This page refreshes automatically every 15 seconds.<br>
Location updates arrive only while the phone has internet and location turned on.</footer>
</div>
<script>
const t = new URLSearchParams(location.search).get('t') || '';
function fmtAgo(sec){ if(sec<60) return sec+' seconds ago'; const m=Math.floor(sec/60);
 if(m<60) return m+(m===1?' minute ago':' minutes ago');
 const h=Math.floor(m/60); return h+(h===1?' hour ':' hours ')+(m%60)+' minutes ago'; }
async function load(){
 try{
  const r = await fetch('api/latest?t='+encodeURIComponent(t));
  const d = await r.json();
  if(!d.latest){ document.getElementById('ago').textContent='No location received yet'; return; }
  const p = d.latest, now = Math.floor(Date.now()/1000), age = now - p.ts;
  document.getElementById('ago').textContent = 'Last update: ' + fmtAgo(age);
  const dot = document.getElementById('dot');
  dot.className = 'live' + (age<120 ? '' : (age<900 ? ' stale' : ' dead'));
  document.getElementById('place').textContent = p.place || 'Place name unavailable';
  document.getElementById('zone').textContent =
    d.zone ? ('Zone: ' + d.zone.charAt(0).toUpperCase() + d.zone.slice(1)) : 'On the move';
  document.getElementById('pin').textContent = p.pincode || '-';
  document.getElementById('batt').textContent = (p.batt!=null ? Math.round(p.batt)+'%' : '-');
  document.getElementById('coords').textContent = p.lat.toFixed(6) + ', ' + p.lon.toFixed(6);
  document.getElementById('acc').textContent = p.acc ? Math.round(p.acc)+' m' : '-';
  document.getElementById('meta').textContent =
    'Updated ' + new Date(p.ts*1000).toLocaleString('en-GB',
      {day:'numeric',month:'short',year:'numeric',hour:'2-digit',minute:'2-digit',second:'2-digit'});
  showOnMap(p.lat, p.lon);
  renderTrail(d.trail);
 }catch(e){ document.getElementById('ago').textContent='Update failed - retrying automatically'; }
}
function showOnMap(lat, lon){
  const bb = [lon-0.01, lat-0.008, lon+0.01, lat+0.008].join(',');
  document.getElementById('map').src =
    'https://www.openstreetmap.org/export/embed.html?bbox='+bb+'&layer=mapnik&marker='+lat+','+lon;
  document.getElementById('gmap').href = 'https://www.google.com/maps?q='+lat+','+lon;
}
const openSet = new Set();
let lastTrailKey = '';
function esc(s){ return String(s||'').replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;'); }
function dayLabel(ts){
 const d = new Date(ts*1000), now = new Date();
 const same = (a,b)=>a.getFullYear()===b.getFullYear()&&a.getMonth()===b.getMonth()&&a.getDate()===b.getDate();
 if(same(d,now)) return 'Today';
 const y = new Date(now.getTime()-86400000);
 if(same(d,y)) return 'Yesterday';
 return d.toLocaleDateString('en-GB',{weekday:'short',day:'numeric',month:'short',year:'numeric'});
}
function renderTrail(trail){
 const key = trail.length + ':' + (trail.length ? trail[0].ts : 0);
 if(key === lastTrailKey) return;
 lastTrailKey = key;
 let html = '', lastDay = '';
 for(const x of trail){
  const dl = dayLabel(x.ts);
  if(dl !== lastDay){ html += '<div class="daysep">' + esc(dl) + '</div>'; lastDay = dl; }
  const when = new Date(x.ts*1000);
  const time = when.toLocaleTimeString('en-GB',{hour:'2-digit',minute:'2-digit'});
  const full = when.toLocaleString('en-GB',{day:'numeric',month:'short',year:'numeric',hour:'2-digit',minute:'2-digit',second:'2-digit'});
  const batt = (x.batt!=null) ? ' <span class="batt">Battery ' + Math.round(x.batt) + '%</span>' : '';
  html += '<details class="loc" data-ts="' + x.ts + '"' + (openSet.has(String(x.ts)) ? ' open' : '') + '>'
   + '<summary>' + esc(time) + ' - ' + esc(x.place || 'Place name unavailable')
   + (x.pincode ? ' (' + esc(x.pincode) + ')' : '') + batt + '</summary>'
   + '<div class="locbody">'
   + 'Time: ' + esc(full) + '<br>'
   + 'Full address: ' + esc(x.display || x.place || '-') + '<br>'
   + 'Coordinates: <span class="coords">' + x.lat.toFixed(6) + ', ' + x.lon.toFixed(6) + '</span><br>'
   + 'Accuracy: ' + (x.acc ? Math.round(x.acc) + ' m' : '-') + '<br>'
   + 'Battery at the time: ' + (x.batt!=null ? Math.round(x.batt) + '%' : '-') + '<br>'
   + '<a href="https://www.google.com/maps?q=' + x.lat + ',' + x.lon + '" target="_blank" rel="noopener">Open in Google Maps</a> '
   + '<button class="mapbtn" data-lat="' + x.lat + '" data-lon="' + x.lon + '">Show on map</button>'
   + '</div></details>';
 }
 document.getElementById('trail').innerHTML =
   html || '<div class="small">No location received yet.</div>';
 applyFilter();
}
function applyFilter(){
 const q = (document.getElementById('search').value || '').toLowerCase().trim();
 const items = document.querySelectorAll('#trail details.loc');
 let shown = 0;
 items.forEach(el => {
  const hit = !q || el.textContent.toLowerCase().includes(q);
  el.style.display = hit ? '' : 'none';
  if(hit) shown++;
 });
 document.querySelectorAll('#trail .daysep').forEach(sep => {
  let n = sep.nextElementSibling, any = false;
  while(n && !n.classList.contains('daysep')){
   if(n.classList.contains('loc') && n.style.display !== 'none'){ any = true; break; }
   n = n.nextElementSibling;
  }
  sep.style.display = any ? '' : 'none';
 });
 document.getElementById('trailcount').textContent =
  items.length ? (shown + ' of ' + items.length + ' locations shown. Tap any entry for full details.') : '';
}
document.getElementById('trail').addEventListener('toggle', e => {
 const el = e.target;
 if(el.classList && el.classList.contains('loc')){
  if(el.open) openSet.add(el.dataset.ts); else openSet.delete(el.dataset.ts);
 }
}, true);
document.getElementById('trail').addEventListener('click', e => {
 const b = e.target.closest('.mapbtn');
 if(!b) return;
 showOnMap(parseFloat(b.dataset.lat), parseFloat(b.dataset.lon));
 document.getElementById('map').scrollIntoView({behavior:'smooth', block:'center'});
});
document.getElementById('openall').addEventListener('click', () => {
 document.querySelectorAll('#trail details.loc').forEach(el => { el.open = true; openSet.add(el.dataset.ts); });
});
document.getElementById('closeall').addEventListener('click', () => {
 document.querySelectorAll('#trail details.loc').forEach(el => { el.open = false; });
 openSet.clear();
});
document.getElementById('search').addEventListener('input', applyFilter);
load(); setInterval(load, 15000);
</script></body></html>"""

REPORT_HTML = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>KEREN Tracker - Location Reporter</title>
<style>
body{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;margin:0;
background:linear-gradient(160deg,#0b1220,#0f172a 55%,#0a1f1c);color:#e2e8f0;
text-align:center;min-height:100vh}
.wrap{max-width:520px;margin:0 auto;padding:32px 20px}
.pin{font-size:44px}
h1{font-size:24px;margin:10px 0 8px}
p{color:#94a3b8;line-height:1.6;font-size:15px}
.big{font-size:22px;font-weight:750;margin:22px 0 8px}
.ok{color:#34d399}.bad{color:#f87171}
#info{color:#cbd5e1;font-size:14px;line-height:1.6}
button{background:linear-gradient(90deg,#0891b2,#059669);color:#fff;border:0;
padding:16px 30px;border-radius:12px;font-size:17px;font-weight:700;cursor:pointer}
</style></head><body><div class="wrap">
<div class="pin">📍</div>
<h1>Live Location Reporter</h1>
<p>Keep this page open. While moving, your location is sent every 75 metres;
while stationary, every 5 minutes - so battery use stays low.</p>
<button id="start">Start sending location</button>
<div class="big" id="status">Stopped</div>
<div id="info"></div>
</div>
<script>
const t = new URLSearchParams(location.search).get('t') || '';
let lastSent = 0, batt = null, lastLat = null, lastLon = null;
if(navigator.getBattery){ navigator.getBattery().then(b=>{ batt=b.level*100;
 b.addEventListener('levelchange',()=>{ batt=b.level*100; }); }); }
function distM(lat1, lon1, lat2, lon2){
 const R = 6371000, dLat = (lat2-lat1)*Math.PI/180, dLon = (lon2-lon1)*Math.PI/180;
 const a = Math.sin(dLat/2)*Math.sin(dLat/2) +
   Math.cos(lat1*Math.PI/180)*Math.cos(lat2*Math.PI/180)*Math.sin(dLon/2)*Math.sin(dLon/2);
 return 2*R*Math.asin(Math.sqrt(a));
}
function queue(){ try{ return JSON.parse(localStorage.getItem('locq')||'[]'); }catch(e){ return []; } }
function setQueue(q){ try{ localStorage.setItem('locq', JSON.stringify(q.slice(-500))); }catch(e){} }
async function post(body){
 const r = await fetch('api/loc?t='+encodeURIComponent(t), {method:'POST',
   headers:{'Content-Type':'application/json'}, body:JSON.stringify(body)});
 return r.json();
}
async function flush(){
 let q = queue(); if(!q.length) return;
 const rest = [];
 for(const p of q){ try{ await post(p); }catch(e){ rest.push(p); } }
 setQueue(rest);
}
async function send(pos){
 const now = Date.now();
 const lat = pos.coords.latitude, lon = pos.coords.longitude;
 // Battery-smart gate: send only on real movement (75m+) or every 5 minutes.
 const moved = (lastLat === null) ? 9999 : distM(lastLat, lastLon, lat, lon);
 const elapsed = now - lastSent;
 if(lastLat !== null && moved < 75 && elapsed < 300000) return;
 lastSent = now; lastLat = lat; lastLon = lon;
 const body = {lat:lat, lon:lon,
   acc:pos.coords.accuracy, batt:batt, ts:Math.floor(now/1000)};
 try{
  const d = await post(body);
  await flush();
  document.getElementById('status').innerHTML =
    '<span class="ok">Location is being sent</span>';
  document.getElementById('info').textContent =
    (d.place||'') + ' | ' + new Date().toLocaleTimeString('en-GB');
 }catch(e){
  const q = queue(); q.push(body); setQueue(q);
  document.getElementById('status').innerHTML =
    '<span class="bad">No internet - points are saved on this phone ('+q.length+')</span>';
  document.getElementById('info').textContent =
    'Saved points will be sent automatically when internet returns.';
 }
}
window.addEventListener('online', flush);
document.getElementById('start').onclick = async () => {
 document.getElementById('start').style.display='none';
 try{ await navigator.wakeLock.request('screen'); }catch(e){}
 navigator.geolocation.watchPosition(send,
   e=>{ document.getElementById('status').innerHTML =
     '<span class="bad">Location permission was not granted</span>'; },
   {enableHighAccuracy:true, maximumAge:5000, timeout:20000});
};
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def _path(self):
        p = urllib.parse.urlparse(self.path).path
        if p.startswith("/tracker"):
            p = p[len("/tracker"):] or "/"
        return p

    def _query(self):
        return urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)

    def _send(self, code, body, ctype="application/json"):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        path = self._path()
        q = self._query()
        token = (q.get("t") or [""])[0]
        if path == "/health":
            return self._send(200, json.dumps({"ok": True}))
        if path == "/view":
            if token != VIEW_TOKEN:
                return self._send(401, "unauthorized", "text/plain")
            return self._send(200, VIEW_HTML, "text/html; charset=utf-8")
        if path == "/report":
            if token != REPORT_TOKEN:
                return self._send(401, "unauthorized", "text/plain")
            return self._send(200, REPORT_HTML, "text/html; charset=utf-8")
        if path == "/api/latest":
            if token != VIEW_TOKEN:
                return self._send(401, json.dumps({"error": "unauthorized"}))
            with _lock:
                conn = db()
                rows = conn.execute(
                    "SELECT ts,lat,lon,acc,batt,place,pincode,display FROM points"
                    " ORDER BY id DESC LIMIT 200"
                ).fetchall()
                zrow = conn.execute(
                    "SELECT value FROM kv WHERE key='current_zone'").fetchone()
                conn.close()
            def row(r):
                return {"ts": r[0], "lat": r[1], "lon": r[2], "acc": r[3],
                        "batt": r[4], "place": r[5], "pincode": r[6], "display": r[7]}
            trail = [row(r) for r in rows]
            return self._send(200, json.dumps(
                {"latest": trail[0] if trail else None, "trail": trail,
                 "zone": zrow[0] if zrow else ""}))
        if path == "/api/status":
            if not STATUS_TOKEN or token != STATUS_TOKEN:
                return self._send(401, json.dumps({"error": "unauthorized"}))
            with _lock:
                conn = db()
                prow = conn.execute(
                    "SELECT ts,lat,lon,acc,batt,place,pincode FROM points"
                    " ORDER BY id DESC LIMIT 1"
                ).fetchone()
                zrow = conn.execute(
                    "SELECT value FROM kv WHERE key='current_zone'").fetchone()
                erows = conn.execute(
                    "SELECT ts,zone,kind FROM events ORDER BY id DESC LIMIT 10"
                ).fetchall()
                conn.close()
            latest = None
            age_s = None
            if prow:
                latest = {"ts": prow[0], "lat": prow[1], "lon": prow[2],
                          "acc": prow[3], "batt": prow[4], "place": prow[5],
                          "pincode": prow[6]}
                age_s = int(time.time()) - int(prow[0])
            events = [{"ts": r[0], "zone": r[1], "kind": r[2]} for r in erows]
            return self._send(200, json.dumps(
                {"latest": latest, "zone": zrow[0] if zrow else "",
                 "age_s": age_s, "events": events}))
        return self._send(404, json.dumps({"error": "not found"}))

    def do_POST(self):
        path = self._path()
        q = self._query()
        token = (q.get("t") or [""])[0] or self.headers.get("X-Token", "")
        if path == "/api/zone/home":
            if token != REPORT_TOKEN:
                return self._send(401, json.dumps({"error": "unauthorized"}))
            try:
                length = int(self.headers.get("Content-Length", 0))
                body = json.loads(self.rfile.read(length).decode("utf-8"))
                lat = float(body["lat"]); lon = float(body["lon"])
                radius = float(body.get("radius") or 500)
            except Exception:
                return self._send(400, json.dumps({"error": "bad body"}))
            with _lock:
                conn = db()
                conn.execute(
                    "INSERT INTO zones(name, lat, lon, radius_m) VALUES(?,?,?,?)"
                    " ON CONFLICT(name) DO UPDATE SET lat=excluded.lat,"
                    " lon=excluded.lon, radius_m=excluded.radius_m",
                    ("home", lat, lon, radius))
                conn.commit()
                conn.close()
            return self._send(200, json.dumps({"ok": True}))
        if path != "/api/loc":
            return self._send(404, json.dumps({"error": "not found"}))
        if token != REPORT_TOKEN:
            return self._send(401, json.dumps({"error": "unauthorized"}))
        try:
            length = int(self.headers.get("Content-Length", 0))
            body = json.loads(self.rfile.read(length).decode("utf-8"))
            lat = float(body["lat"]); lon = float(body["lon"])
            acc = body.get("acc"); batt = body.get("batt")
            ts = int(body.get("ts") or time.time())
        except Exception:
            return self._send(400, json.dumps({"error": "bad body"}))
        place, pincode, display = reverse_geocode(lat, lon)
        with _lock:
            conn = db()
            conn.execute(
                "INSERT INTO points(ts,lat,lon,acc,batt,place,pincode,display)"
                " VALUES(?,?,?,?,?,?,?,?)",
                (ts, lat, lon, acc, batt, place, pincode, display))
            conn.commit()
            zone = zone_state(conn, lat, lon, ts)
            conn.close()
        return self._send(200, json.dumps(
            {"ok": True, "place": place, "pincode": pincode, "zone": zone}))


if __name__ == "__main__":
    with _lock:
        db().close()
    ThreadingHTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
