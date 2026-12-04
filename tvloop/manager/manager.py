"""ComPhone TV Loop - Windows manager.

Finds the screens on the local network by itself, opens the main screen's panel,
and installs / updates the player app on every screen with one click.
Runs a small local web UI and shows it in an Edge app window.
"""
import ipaddress
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.request
import webbrowser
import zipfile
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

UI_PORT = 8765
APP_PORT = 8080
PKG = "com.comphone.tvloop"
APK_URL = "https://github.com/bnayaav/Releases/releases/latest/download/ComPhoneTVLoop.apk"
LATEST_API = "https://api.github.com/repos/bnayaav/Releases/releases/latest"
PT_URL = "https://dl.google.com/android/repository/platform-tools-latest-windows.zip"

APPDIR = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "ComPhoneTVLoop")
os.makedirs(APPDIR, exist_ok=True)
KNOWN_FILE = os.path.join(APPDIR, "devices.json")
NO_WINDOW = 0x08000000 if os.name == "nt" else 0

DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))

state = {"log": [], "busy": False, "last_ping": 0.0, "devices": [], "scanning": False, "latest": None}
lock = threading.Lock()


def log(msg):
    with lock:
        state["log"].append(time.strftime("%H:%M:%S ") + msg)
        state["log"] = state["log"][-400:]


# ---------------------------------------------------------------- persistence

def load_known():
    try:
        with open(KNOWN_FILE, "r", encoding="utf-8") as f:
            return json.load(f)
    except Exception:
        return {"ips": []}


def save_known(ips):
    k = load_known()
    s = list(dict.fromkeys(k.get("ips", []) + list(ips)))
    k["ips"] = s
    with open(KNOWN_FILE, "w", encoding="utf-8") as f:
        json.dump(k, f)


def forget(ip):
    k = load_known()
    k["ips"] = [x for x in k.get("ips", []) if x != ip]
    with open(KNOWN_FILE, "w", encoding="utf-8") as f:
        json.dump(k, f)


# ---------------------------------------------------------------- network scan

def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except Exception:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except Exception:
        pass
    return [ip for ip in ips if ipaddress.ip_address(ip).is_private and not ip.startswith("127.")]


def http_json(url, timeout=1.0):
    with DIRECT.open(url, timeout=timeout) as r:
        return json.loads(r.read().decode("utf-8"))


def port_open(ip, port, timeout=0.5):
    try:
        with socket.create_connection((ip, port), timeout=timeout):
            return True
    except Exception:
        return False


def probe(ip):
    d = None
    try:
        st = http_json(f"http://{ip}:{APP_PORT}/api/status", 1.2)
        d = {
            "ip": ip,
            "app": True,
            "device": st.get("device", ""),
            "role": st.get("role", "main"),
            "master": st.get("master", ""),
            "videos": len(st.get("videos", [])),
            "playing": st.get("playing") or "",
            "visible": bool(st.get("visible")),
            "ver": st.get("ver", ""),
            "verCode": st.get("verCode", 0),
            "sync": st.get("syncState", ""),
            "masterOnline": st.get("masterOnline", False),
        }
    except Exception:
        pass
    if d is None and port_open(ip, 5555):
        d = {"ip": ip, "app": False, "device": "מכשיר אנדרואיד (ADB פתוח)", "role": "", "videos": 0}
    if d is not None:
        d["adb"] = port_open(ip, 5555, 0.4) if d.get("app") else True
    return d


def scan():
    with lock:
        if state["scanning"]:
            return
        state["scanning"] = True
    try:
        targets = set(load_known().get("ips", []))
        for me in local_ips():
            net = ipaddress.ip_network(me + "/24", strict=False)
            for h in net.hosts():
                if str(h) != me:
                    targets.add(str(h))
        found = []
        with ThreadPoolExecutor(max_workers=128) as ex:
            for r in ex.map(probe, sorted(targets, key=lambda x: tuple(int(p) for p in x.split(".")))):
                if r:
                    found.append(r)
        save_known([d["ip"] for d in found if d.get("app")])
        with lock:
            state["devices"] = found
    finally:
        with lock:
            state["scanning"] = False


def latest_version():
    try:
        tag = http_json(LATEST_API, 6).get("tag_name", "")
        n = int(tag.split("-")[-1])
        state["latest"] = n
    except Exception:
        pass


# ---------------------------------------------------------------- adb / install

def find_adb():
    local = os.path.join(APPDIR, "platform-tools", "adb.exe")
    if os.path.exists(local):
        return local
    p = shutil.which("adb")
    if p:
        return p
    log("מוריד את כלי ADB של גוגל (פעם אחת בלבד)…")
    z = os.path.join(APPDIR, "platform-tools.zip")
    with DIRECT.open(PT_URL, timeout=120) as r, open(z, "wb") as f:
        shutil.copyfileobj(r, f)
    with zipfile.ZipFile(z) as zf:
        zf.extractall(APPDIR)
    os.remove(z)
    return local


def adb(adb_path, *args, timeout=60):
    try:
        r = subprocess.run([adb_path, *args], capture_output=True, text=True, timeout=timeout,
                           creationflags=NO_WINDOW, encoding="utf-8", errors="replace")
        return (r.stdout + r.stderr).strip()
    except subprocess.TimeoutExpired:
        return "timeout"


def download_apk():
    path = os.path.join(APPDIR, "ComPhoneTVLoop.apk")
    log("מוריד את הגרסה האחרונה של האפליקציה…")
    with urllib.request.urlopen(APK_URL, timeout=120) as r, open(path, "wb") as f:
        shutil.copyfileobj(r, f)
    if os.path.getsize(path) < 10000:
        raise RuntimeError("הורדת האפליקציה נכשלה")
    return path


def install_one(adb_path, apk, ip):
    serial = f"{ip}:5555"
    log(f"{ip}: מתחבר…")
    adb(adb_path, "disconnect", serial, timeout=10)
    out = adb(adb_path, "connect", serial, timeout=15)
    if "refused" in out or "cannot" in out or "failed to connect" in out:
        log(f"{ip}: ✗ ADB סגור במכשיר. במכשיר ישן: חבר בכבל USB, לחץ 'הפעל ADB ברשת', ונסה שוב.")
        return False
    for i in range(30):
        st = adb(adb_path, "-s", serial, "get-state", timeout=8)
        if st.strip() == "device":
            break
        if i == 0:
            log(f"{ip}: ⚠ אשר את חלון 'לאפשר ניפוי באגים' על המסך (סמן 'אפשר תמיד')")
        if "unauthorized" not in st and "authenticat" not in st and i > 2:
            adb(adb_path, "connect", serial, timeout=15)
        time.sleep(2)
    else:
        log(f"{ip}: ✗ לא אושר חיבור במסך")
        return False
    log(f"{ip}: מתקין…")
    out = adb(adb_path, "-s", serial, "install", "-r", "-g", apk, timeout=180)
    if "Success" not in out:
        out2 = adb(adb_path, "-s", serial, "install", "-r", apk, timeout=180)
        if "Success" not in out2:
            log(f"{ip}: ✗ ההתקנה נכשלה: {out2[-200:]}")
            return False
    sh = lambda *a: adb(adb_path, "-s", serial, "shell", *a, timeout=20)
    sh("appops", "set", PKG, "SYSTEM_ALERT_WINDOW", "allow")
    sh("dumpsys", "deviceidle", "whitelist", "+" + PKG)
    sh("cmd", "appops", "set", PKG, "RUN_IN_BACKGROUND", "allow")
    sh("cmd", "appops", "set", PKG, "RUN_ANY_IN_BACKGROUND", "allow")
    for ns, key, val in [("secure", "screensaver_enabled", "0"),
                         ("secure", "screensaver_activate_on_sleep", "0"),
                         ("secure", "screensaver_activate_on_dock", "0"),
                         ("system", "screen_off_timeout", "2147483647"),
                         ("secure", "sleep_timeout", "2147483647"),
                         ("secure", "attentive_timeout", "2147483647"),
                         ("global", "stay_on_while_plugged_in", "7")]:
        sh("settings", "put", ns, key, val)
    sh("am", "start", "-n", PKG + "/.MainActivity")
    log(f"{ip}: ✓ הותקן ופועל")
    save_known([ip])
    return True


def install_job(ips):
    try:
        adb_path = find_adb()
        apk = download_apk()
        ok = 0
        for ip in ips:
            try:
                if install_one(adb_path, apk, ip):
                    ok += 1
            except Exception as e:
                log(f"{ip}: ✗ {e}")
        log(f"סיום: {ok} מתוך {len(ips)} הותקנו בהצלחה")
        time.sleep(4)
        scan()
    except Exception as e:
        log(f"✗ שגיאה: {e}")
    finally:
        with lock:
            state["busy"] = False


def usb_tcpip_job():
    try:
        adb_path = find_adb()
        out = adb(adb_path, "devices", timeout=10)
        lines = [l for l in out.splitlines()[1:] if l.strip() and ":" not in l.split()[0]]
        if not lines:
            log("✗ לא נמצא מכשיר מחובר בכבל USB. חבר, אשר את החלון במכשיר ונסה שוב.")
            return
        for l in lines:
            serial, st = l.split()[0], l.split()[-1]
            if st != "device":
                log(f"{serial}: ⚠ אשר את חלון ניפוי הבאגים במכשיר ונסה שוב")
                continue
            ipout = adb(adb_path, "-s", serial, "shell", "ip", "-f", "inet", "addr", "show", "wlan0", timeout=10)
            ip = ""
            for part in ipout.split():
                if part.count(".") == 3 and "/" in part:
                    ip = part.split("/")[0]
            adb(adb_path, "-s", serial, "tcpip", "5555", timeout=15)
            log(f"{serial}: ✓ ADB ברשת הופעל{(' · כתובת ' + ip) if ip else ''}. אפשר לנתק את הכבל.")
            if ip:
                save_known([ip])
        time.sleep(3)
        scan()
    except Exception as e:
        log(f"✗ שגיאה: {e}")
    finally:
        with lock:
            state["busy"] = False


# ---------------------------------------------------------------- web ui

def resource(name):
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, name)


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def send(self, code, body, ctype="application/json; charset=utf-8"):
        b = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def body(self):
        n = int(self.headers.get("Content-Length", "0") or 0)
        return json.loads(self.rfile.read(n).decode("utf-8") or "{}") if n else {}

    def do_GET(self):
        state["last_ping"] = time.time()
        if self.path == "/" or self.path.startswith("/?"):
            with open(resource("ui.html"), "rb") as f:
                return self.send(200, f.read(), "text/html; charset=utf-8")
        if self.path.startswith("/api/state"):
            with lock:
                return self.send(200, json.dumps({
                    "devices": state["devices"], "scanning": state["scanning"], "busy": state["busy"],
                    "log": state["log"][-80:], "latest": state["latest"], "me": local_ips(),
                }, ensure_ascii=False))
        self.send(404, "{}")

    def do_POST(self):
        state["last_ping"] = time.time()
        b = self.body()
        if self.path == "/api/scan":
            threading.Thread(target=scan, daemon=True).start()
            return self.send(200, "{}")
        if self.path in ("/api/install", "/api/usb"):
            with lock:
                if state["busy"]:
                    return self.send(409, json.dumps({"error": "פעולה אחרת עדיין רצה"}, ensure_ascii=False))
                state["busy"] = True
            if self.path == "/api/install":
                ips = [ip.strip() for ip in b.get("ips", []) if ip.strip()]
                threading.Thread(target=install_job, args=(ips,), daemon=True).start()
            else:
                threading.Thread(target=usb_tcpip_job, daemon=True).start()
            return self.send(200, "{}")
        if self.path == "/api/add":
            ip = b.get("ip", "").strip()
            try:
                ipaddress.ip_address(ip)
            except ValueError:
                return self.send(400, json.dumps({"error": "כתובת לא תקינה"}, ensure_ascii=False))
            save_known([ip])
            threading.Thread(target=scan, daemon=True).start()
            return self.send(200, "{}")
        if self.path == "/api/forget":
            forget(b.get("ip", ""))
            with lock:
                state["devices"] = [d for d in state["devices"] if d["ip"] != b.get("ip")]
            return self.send(200, "{}")
        if self.path == "/api/open":
            webbrowser.open(b.get("url", ""))
            return self.send(200, "{}")
        if self.path == "/api/quit":
            self.send(200, "{}")
            threading.Thread(target=lambda: (time.sleep(0.3), os._exit(0)), daemon=True).start()
            return
        self.send(404, "{}")


def open_window(url):
    edge_paths = [
        os.path.join(os.environ.get("ProgramFiles(x86)", ""), "Microsoft", "Edge", "Application", "msedge.exe"),
        os.path.join(os.environ.get("ProgramFiles", ""), "Microsoft", "Edge", "Application", "msedge.exe"),
    ]
    for p in edge_paths:
        if p and os.path.exists(p):
            try:
                subprocess.Popen([p, f"--app={url}", "--window-size=1000,860"], creationflags=NO_WINDOW)
                return
            except Exception:
                pass
    webbrowser.open(url)


def watchdog():
    # Exit when the window has been closed for a while.
    while True:
        time.sleep(10)
        # Browsers throttle timers in minimized windows, so allow a long gap before quitting.
        if state["last_ping"] and time.time() - state["last_ping"] > 1800 and not state["busy"]:
            os._exit(0)


def main():
    url = f"http://127.0.0.1:{UI_PORT}/"
    try:
        srv = ThreadingHTTPServer(("127.0.0.1", UI_PORT), Handler)
    except OSError:
        open_window(url)  # already running
        return
    threading.Thread(target=scan, daemon=True).start()
    threading.Thread(target=latest_version, daemon=True).start()
    threading.Thread(target=watchdog, daemon=True).start()
    open_window(url)
    srv.serve_forever()


if __name__ == "__main__":
    main()
