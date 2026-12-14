# Claude's pause switch (/api/claude, 2026-11-30): runs a throwaway copy of Atlas (pc mode, port 18765, no scans)
# and checks the switch, the tracker's own sign-in and what that sign-in may not do.
#   python tests/claude_switch.py [the Atlas folder; this one if left out]
import os, sys, json, shutil, threading, http.client, time, tempfile
SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
T = tempfile.mkdtemp(prefix="atest-")
for f in os.listdir(SRC):
    p = os.path.join(SRC, f)
    if os.path.isfile(p) and (f.endswith(".py") or f in ("map.html", "atlas.config.example.json")): shutil.copy(p, T)   # never devices or keys
shutil.copytree(os.path.join(SRC, "static"), os.path.join(T, "static"))
c = json.load(open(os.path.join(T, "atlas.config.example.json")))
c["port"] = 18765; c.pop("wait_for", None)
json.dump(c, open(os.path.join(T, "atlas.config.json"), "w"))
sys.path.insert(0, T); os.chdir(T)
import atlas_service as A, security as sec
from http.server import ThreadingHTTPServer
srv = ThreadingHTTPServer(("127.0.0.1", 18765), A.Handler)
threading.Thread(target=srv.serve_forever, daemon=True).start()
H = "127.0.0.1:18765"
RES = []
def check(name, ok, detail=""):
    RES.append(bool(ok)); print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail and not ok else ""))
def req(m, path, body=None, tok=None, ua=None, hdr=None):
    cn = http.client.HTTPConnection("127.0.0.1", 18765, timeout=10)
    h = {"Host": H}
    if tok: h["Cookie"] = "atlas=" + tok
    if ua: h["User-Agent"] = ua
    if m == "POST": h["X-Atlas"] = "1"; h["Content-Type"] = "application/json"
    h.update(hdr or {})
    cn.request(m, path, body=json.dumps(body) if body is not None else None, headers=h)
    r = cn.getresponse(); b = r.read(); cn.close()
    try: j = json.loads(b)
    except Exception: j = None
    return r.status, j, dict(r.getheaders())

phone = sec.new_device("Android launcher", "phone")
s, j, _ = req("GET", "/api/claude")
check("switch needs sign-in", s == 401, s)
s, j, _ = req("GET", "/api/claude", tok=phone)
check("no switch yet: running, no numbers", s == 200 and j["control"]["want"] == "running" and j["numbers"] is None and j["now"].endswith("Z"), j)
s, j, _ = req("POST", "/api/claude", {"want": "stop"}, tok=phone)
check("unknown want refused", s == 400, s)
s, j, _ = req("POST", "/api/claude", {"want": "paused"}, tok=phone, hdr={"X-Atlas": "0"})
check("POST without X-Atlas refused", s == 403, s)
s, j, _ = req("POST", "/api/claude", {"want": "paused"}, tok=phone, hdr={"Origin": "https://evil.example"})
check("POST from a foreign page refused", s == 403, s)
s, j, _ = req("POST", "/api/claude", {"want": "paused"}, tok=phone)
at1 = j and j["control"]["at"]
check("phone pauses", s == 200 and j["control"]["want"] == "paused" and j["control"]["by"] == "Android launcher" and at1, j)
time.sleep(1.1)
s, j, _ = req("POST", "/api/claude", {"want": "paused"}, tok=phone)
check("pausing again keeps the first press's time", s == 200 and j["control"]["at"] == at1, j)
s, j, _ = req("POST", "/api/claude/numbers", {"numbers": {"v": 2}}, tok=phone)
check("a phone can't send numbers", s == 403, s)

# pairing the tracker through /pair, the way the PC does it
code = sec.new_pair_code()
s, j, h = req("GET", "/pair?code=" + code, ua="ClaudeProcessTracker/6 (V1PROXY)")
ck = h.get("Set-Cookie", "")
tr = ck.split("atlas=")[1].split(";")[0] if "atlas=" in ck else None
check("tracker pairs and gets its own sign-in", s == 200 and tr, (s, ck[:40]))
s, j, _ = req("GET", "/api/whoami", tok=tr)
check("tracker is named for its PC, kind tracker", s == 200 and j["name"] == "Claude tracker on V1PROXY" and j["kind"] == "tracker", j)
for path in ("/", "/map.json", "/api/ls?path=x", "/api/devices", "/launcher/latest.json", "/settings"):
    s, j, _ = req("GET", path, tok=tr)
    check(f"tracker refused GET {path}", s == 403, s)
for path, body in (("/api/rename", {"path": "x", "name": "y"}), ("/api/delete", {"items": []}), ("/settings", {"tone": "red"}), ("/api/clientlog", {"msg": "x"})):
    s, j, _ = req("POST", path, body, tok=tr)
    check(f"tracker refused POST {path}", s == 403, s)
s, j, _ = req("GET", "/api/claude/control", tok=tr)
check("tracker reads the switch", s == 200 and j["control"]["want"] == "paused" and j["control"]["at"] == at1 and "numbers" not in j, j)
nums = {"v": 2, "every": 120, "have": "paused", "seen": at1, "rows": [{"kind": "total", "procs": 3}]}
s, j, _ = req("POST", "/api/claude/numbers", {"numbers": nums}, tok=tr)
check("tracker sends numbers and gets the switch back", s == 200 and j["control"]["want"] == "paused", j)
s, j, _ = req("POST", "/api/claude/numbers", {"numbers": [1]}, tok=tr)
check("numbers must be an object", s == 400, s)
s, j, _ = req("GET", "/api/claude", tok=phone)
check("phone sees the numbers and when they came", s == 200 and j["numbers"] == nums and j["received"].endswith("Z"), j)
# the restart rule: only with the switch as the tracker last saw it
s, j, _ = req("POST", "/api/claude", {"want": "running", "why": "restart", "if_at": "2000-01-01T00:00:00Z"}, tok=tr)
check("tracker's restart reset refused when the switch changed", s == 409 and j["control"]["want"] == "paused", (s, j))
s, j, _ = req("POST", "/api/claude", {"want": "running", "why": "restart", "if_at": at1}, tok=tr)
check("tracker's restart reset", s == 200 and j["control"]["want"] == "running" and j["control"]["why"] == "restart" and j["control"]["by"] == "Claude tracker on V1PROXY", j)
s, j, _ = req("POST", "/api/claude", {"want": "paused", "why": "restart"}, tok=phone)
check("only the tracker gives a why", s == 200 and "why" not in j["control"], j)
s, j, _ = req("POST", "/api/claude", {"want": "running"}, tok=phone)
check("phone resumes", s == 200 and j["control"]["want"] == "running" and "why" not in j["control"], j)
# a normal phone pairing still works and is a phone
code = sec.new_pair_code()
s, j, h = req("GET", "/pair?code=" + code, ua="Mozilla/5.0 (Linux; Android 14) AtlasLauncher/1.7.1")
tok2 = h.get("Set-Cookie", "").split("atlas=")[1].split(";")[0]
s, j, _ = req("GET", "/api/whoami", tok=tok2)
check("a phone still pairs as a phone", j["kind"] == "phone" and j["name"] == "Android launcher", j)
s, j, _ = req("GET", "/api/devices", tok=tok2)
check("devices list shows the tracker", any(d["name"] == "Claude tracker on V1PROXY" and d["kind"] == "tracker" for d in j["devices"]), j)
# a fake tracker name can't smuggle markup or a long name
code = sec.new_pair_code()
s, j, h = req("GET", "/pair?code=" + code, ua="ClaudeProcessTracker/6 (<b>x</b>)")
tok3 = h.get("Set-Cookie", "").split("atlas=")[1].split(";")[0]
s, j, _ = req("GET", "/api/whoami", tok=tok3)
check("odd tracker names are not taken", j["kind"] == "phone" and "<" not in j["name"], j)
st = json.load(open(os.path.join(T, "claude.json")))
check("state file holds switch and numbers", st["control"]["want"] == "running" and st["numbers"] == nums, st)
srv.shutdown(); shutil.rmtree(T, ignore_errors=True)
print(f"{sum(RES)}/{len(RES)} passed"); sys.exit(0 if all(RES) else 1)
