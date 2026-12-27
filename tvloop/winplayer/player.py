"""ComPhone TV Loop - Windows player.

The same player as the Android app, for a Windows laptop or PC:
full-screen looping videos, the same web panel on port 8080, Solo / Sync with the
main screen, automatic discovery, start with Windows, no sleep, and a watchdog that
restarts the player by itself if the picture freezes.
"""
import ctypes
import json
import os
import platform
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

PORT = int(os.environ.get("TVLOOP_PORT", 8080))
MASTER_PORT = int(os.environ.get("TVLOOP_MASTER_PORT", PORT))  # testing only
DISC_PORT = 8089
TAG = "TVLOOP1"
EXT = (".mp4", ".mkv", ".webm", ".mov", ".avi", ".3gp", ".ts", ".m4v")
APPNAME = "ComPhoneTVLoop"
EXE_NAME = "ComPhoneTVLoop-Player.exe"

BASE = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), APPNAME, "player")
os.makedirs(BASE, exist_ok=True)
DIRECT = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def res(name):
    root = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    p = os.path.join(root, name)
    if not os.path.exists(p):
        p = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "app", "src", "main", "assets", name)
    return p


def read_build():
    try:
        with open(res("build.txt"), encoding="utf-8") as f:
            return int(f.read().strip() or 0)
    except Exception:
        return 0


BUILD = read_build()


def now_ms():
    return int(time.monotonic() * 1000)


def log(*a):
    try:
        with open(os.path.join(BASE, "player.log"), "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + " ".join(str(x) for x in a) + "\n")
    except Exception:
        pass


# ------------------------------------------------------------------ settings / store

class Prefs:
    def __init__(self, path):
        self.path = path
        self.lock = threading.RLock()
        try:
            with open(path, encoding="utf-8") as f:
                self.d = json.load(f)
        except Exception:
            self.d = {}

    def get(self, k, default=None):
        with self.lock:
            return self.d.get(k, default)

    def put(self, **kv):
        with self.lock:
            self.d.update(kv)
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.d, f, ensure_ascii=False)
            os.replace(tmp, self.path)

    def remove(self, k):
        with self.lock:
            if k in self.d:
                del self.d[k]
                self.put()


def clean(n):
    if not n:
        return ""
    n = n.replace("\\", "/").split("/")[-1]
    n = "".join("_" if (ord(c) < 32 or c in '"*:<>?|') else c for c in n).strip()
    n = n.lstrip(".")
    if len(n) > 120:
        root, ext = os.path.splitext(n)
        n = root[:120 - len(ext)] + ext
    return n


def is_video(n):
    return n.lower().endswith(EXT)


class Store:
    def __init__(self):
        self.p = Prefs(os.path.join(BASE, "settings.json"))
        self.lock = threading.RLock()
        self.own = os.path.join(BASE, "videos")
        self.syn = os.path.join(BASE, "synced")
        self.own_t = os.path.join(BASE, "thumbs")
        self.syn_t = os.path.join(BASE, "thumbs_sync")
        for d in (self.own, self.syn, self.own_t, self.syn_t):
            os.makedirs(d, exist_ok=True)
            for f in os.listdir(d):
                if f.endswith(".part"):
                    try:
                        os.remove(os.path.join(d, f))
                    except Exception:
                        pass

    # roles
    def role(self):
        return self.p.get("role", "auto")

    def master(self):
        return self.p.get("master", "")

    def is_follower(self):
        return self.role() == "follower" and bool(self.master())

    def set_role(self, role, master=""):
        self.p.put(role="follower" if role == "follower" else "main", master=(master or "").strip())

    def dir(self):
        return self.syn if self.is_follower() else self.own

    def tdir(self):
        return self.syn_t if self.is_follower() else self.own_t

    def k(self, key):
        return "s_" + key if self.is_follower() else key

    # files
    def file(self, name):
        n = clean(name)
        return os.path.join(self.dir(), n) if n else None

    def unique(self, n):
        n = clean(n) or "video.mp4"
        if not is_video(n):
            n += ".mp4"
        if not os.path.exists(os.path.join(self.dir(), n)):
            return n
        root, ext = os.path.splitext(n)
        i = 2
        while os.path.exists(os.path.join(self.dir(), f"{root} ({i}){ext}")):
            i += 1
        return f"{root} ({i}){ext}"

    def all(self):
        with self.lock:
            d = self.dir()
            disk = sorted((f for f in os.listdir(d) if os.path.isfile(os.path.join(d, f)) and is_video(f)), key=str.lower)
            out = [n for n in self.p.get(self.k("order"), []) if n in disk]
            out = list(dict.fromkeys(out))
            out += [n for n in disk if n not in out]
            return out

    def disabled(self):
        return set(self.p.get(self.k("disabled"), []))

    def playlist(self):
        off = self.disabled()
        return [n for n in self.all() if n not in off]

    def set_order(self, names):
        self.p.put(**{self.k("order"): list(names)})

    def add_to_end(self, name):
        o = [n for n in self.all() if n != name] + [name]
        self.set_order(o)

    def set_enabled(self, name, on):
        s = self.disabled()
        if on:
            s.discard(name)
        else:
            s.add(name)
        self.p.put(**{self.k("disabled"): sorted(s)})

    def set_disabled_all(self, names):
        self.p.put(**{self.k("disabled"): sorted(names)})

    def delete(self, name):
        with self.lock:
            f = self.file(name)
            ok = False
            if f and os.path.exists(f):
                try:
                    os.remove(f)
                    ok = True
                except Exception:
                    pass
            t = self.thumb_path(name)
            if t and os.path.exists(t):
                try:
                    os.remove(t)
                except Exception:
                    pass
            self.set_order([n for n in self.all() if n != name])
            self.set_enabled(name, True)
            return ok

    def thumb_path(self, name):
        n = clean(name)
        return os.path.join(self.tdir(), n + ".jpg") if n else None

    def has_thumb(self, name):
        t, v = self.thumb_path(name), self.file(name)
        return bool(t and v and os.path.exists(t) and os.path.exists(v) and os.path.getmtime(t) >= os.path.getmtime(v))

    def dur(self, name):
        f = self.file(name)
        if not f or not os.path.exists(f):
            return 0
        return self.p.get("durs", {}).get(f"{name}|{os.path.getsize(f)}", 0)

    def set_dur(self, name, ms):
        f = self.file(name)
        if not f or not os.path.exists(f):
            return
        d = dict(self.p.get("durs", {}))
        d[f"{name}|{os.path.getsize(f)}"] = int(ms)
        self.p.put(durs=d)

    # settings
    def muted(self):
        return bool(self.p.get("mute", False))

    def watchdog(self):
        return bool(self.p.get("watchdog", True))

    def fit(self):
        return self.p.get("fit", "fit")


store = Store()


def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        try:
            return socket.gethostbyname(socket.gethostname())
        except Exception:
            return None


def panel_url():
    ip = local_ip()
    return f"http://{ip}:{PORT}" if ip else "אין חיבור רשת"


# ------------------------------------------------------------------ player bridge (page <-> python)

class Player:
    lock = threading.Lock()
    current = None
    pos = 0
    pos_at = 0
    playing = False
    dur = 0
    last_poll = 0
    last_progress = 0
    last_pos_seen = -1
    seq = 0
    cmd = {"type": "reload"}
    pause_until = 0
    restart_flag = False
    ever_played = False

    @classmethod
    def command(cls, **c):
        with cls.lock:
            cls.seq += 1
            cls.cmd = c

    @classmethod
    def position_now(cls):
        p = cls.pos
        if cls.playing:
            p += now_ms() - cls.pos_at
        if cls.dur > 0 and p > cls.dur:
            p = cls.dur
        return p

    @classmethod
    def visible(cls):
        return now_ms() - cls.last_poll < 5000


# ------------------------------------------------------------------ followers (when this computer is the main screen)

class Followers:
    p = Prefs(os.path.join(BASE, "followers.json"))
    lock = threading.RLock()
    live = {}

    @classmethod
    def _get(cls, ip):
        o = dict(cls.p.get(ip) or {})
        o.setdefault("cal", 0)
        o.setdefault("mode", "sync")
        o.setdefault("list", [])
        o.setdefault("label", "")
        return o

    @classmethod
    def add(cls, ip):
        with cls.lock:
            if ip and cls.p.get(ip) is None:
                cls.p.put(**{ip: cls._get(ip)})

    @classmethod
    def set(cls, ip, key, value):
        with cls.lock:
            o = cls._get(ip)
            o[key] = value
            cls.p.put(**{ip: o})

    @classmethod
    def cal(cls, ip):
        return int(cls._get(ip).get("cal", 0)) if cls.p.get(ip) else 0

    @classmethod
    def add_cal(cls, ip, d):
        cls.add(ip)
        cls.set(ip, "cal", max(-2000, min(2000, cls.cal(ip) + d)))

    @classmethod
    def remove(cls, ip):
        with cls.lock:
            cls.p.remove(ip)
            cls.live.pop(ip, None)

    @classmethod
    def forget_video(cls, name):
        with cls.lock:
            for ip in list(cls.p.d.keys()):
                l = cls._get(ip).get("list", [])
                if name in l:
                    cls.set(ip, "list", [n for n in l if n != name])

    @classmethod
    def seen(cls, ip, q):
        cls.add(ip)
        with cls.lock:
            cls.live[ip] = {"seen": now_ms(), "dev": q.get("dev", ""), "playing": q.get("playing", ""),
                            "state": q.get("state", "")}

    @classmethod
    def list(cls):
        out = []
        with cls.lock:
            for ip in cls.p.d.keys():
                o = cls._get(ip)
                o["ip"] = ip
                lv = cls.live.get(ip, {})
                o.update({k: v for k, v in lv.items() if k != "seen"})
                o["online"] = bool(lv) and now_ms() - lv.get("seen", 0) < 8000
                out.append(o)
        return out


# ------------------------------------------------------------------ sync client (when this computer follows a main screen)

class Sync:
    state = ""
    last_ok = 0
    following = True
    offset = 0
    samples = []
    follow = None  # (name, pos, localRef, isPlaying)
    downloading = False
    dl_lock = threading.Lock()

    @classmethod
    def online(cls):
        return now_ms() - cls.last_ok < 6000

    @classmethod
    def base(cls):
        return f"http://{store.master()}:{MASTER_PORT}"

    @classmethod
    def loop(cls):
        while True:
            sleep = 1.0
            try:
                if store.is_follower():
                    cls.tick()
                    sleep = 0.3
                else:
                    cls.state = ""
                    cls.samples = []
                    cls.follow = None
                    sleep = 3.0
            except Exception:
                cls.state = f"אין חיבור למכשיר הראשי ({store.master()})"
                if not cls.online():
                    cls.follow = None
            time.sleep(sleep)

    @classmethod
    def tick(cls):
        q = urllib.parse.urlencode({"dev": device_name(), "playing": Player.current or "", "state": cls.state})
        t0 = now_ms()
        with DIRECT.open(cls.base() + "/api/sync?" + q, timeout=2.5) as r:
            j = json.loads(r.read().decode("utf-8"))
        t1 = now_ms()
        rtt = t1 - t0
        cls.samples.append((rtt, j["t"] + rtt // 2 - t1))
        cls.samples = cls.samples[-40:]
        cls.offset = min(cls.samples)[1]
        cls.last_ok = t1

        mute, fit = bool(j.get("mute", False)), j.get("fit", "fit")
        if mute != store.muted() or fit != store.fit():
            store.p.put(mute=mute, fit=fit)
            Player.command(type="settings")

        order, off, missing = [], set(), []
        for v in j.get("videos", []):
            n = v["name"]
            order.append(n)
            if not v.get("on", True):
                off.add(n)
            f = store.file(n)
            if not f or not os.path.exists(f) or os.path.getsize(f) != v.get("size", -1):
                missing.append(v)
        changed = False
        for n in store.all():
            if n not in order:
                store.delete(n)
                changed = True
        expected = [n for n in order if os.path.exists(store.file(n) or "")]
        if expected != store.all() or off != store.disabled():
            changed = True
        store.set_order(order)
        store.set_disabled_all(off)
        if changed:
            Player.command(type="reload")

        if missing:
            playing_now = j.get("playing") or ""
            missing.sort(key=lambda v: (v.get("name") != playing_now, v.get("size", 0)))
            cls.start_downloads(missing, len(order))
        elif not cls.downloading:
            cls.state = "מסונכרן"

        cls.following = bool(j.get("follow", True))
        playing = j.get("playing")
        if cls.following and playing:
            local_ref = j["t"] - cls.offset - int(j.get("cal", 0))
            cls.follow = (playing, int(j.get("pos", 0)), local_ref, bool(j.get("isPlaying", True)))
        else:
            cls.follow = None

    @classmethod
    def start_downloads(cls, missing, total):
        with cls.dl_lock:
            if cls.downloading:
                return
            cls.downloading = True

        def run():
            try:
                done = total - len(missing)
                for v in missing:
                    if not store.is_follower():
                        break
                    cls.download(v["name"], v.get("size", 0), done + 1, total)
                    done += 1
                    Player.command(type="reload")
                cls.state = "מסונכרן"
            except Exception as e:
                log("download failed", e)
                cls.state = "הורדה נכשלה, מנסה שוב…"
            finally:
                cls.downloading = False

        threading.Thread(target=run, daemon=True).start()

    @classmethod
    def download(cls, name, size, idx, total):
        n = clean(name)
        d = store.dir()
        part, fin = os.path.join(d, n + ".part"), os.path.join(d, n)
        got, last = 0, 0
        try:
            with DIRECT.open(cls.base() + "/dl?name=" + urllib.parse.quote(name), timeout=30) as r, open(part, "wb") as f:
                while True:
                    b = r.read(256 * 1024)
                    if not b:
                        break
                    f.write(b)
                    got += len(b)
                    if now_ms() - last > 500:
                        last = now_ms()
                        pct = int(got * 100 / size) if size else 0
                        cls.state = f"מוריד סרטון {idx} מתוך {total} · {pct}%"
            if size and got != size:
                raise IOError("short download")
            if os.path.exists(fin):
                os.remove(fin)
            os.replace(part, fin)
        except Exception:
            try:
                os.remove(part)
            except Exception:
                pass
            raise


def post(url):
    try:
        req = urllib.request.Request(url, data=b"", method="POST")
        with DIRECT.open(req, timeout=4) as r:
            return None if r.status == 200 else f"HTTP {r.status}"
    except Exception as e:
        return type(e).__name__


def device_name():
    return f"מחשב Windows · {platform.node()}"


# ------------------------------------------------------------------ discovery (same protocol as the Android app)

class Discovery:
    peers = {}

    @classmethod
    def send_loop(cls):
        while True:
            try:
                ip = local_ip()
                if ip and not store.is_follower():
                    msg = f"{TAG}|{ip}|{len(store.all())}|{store.role()}".encode("utf-8")
                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                    for dst in ("255.255.255.255", ip.rsplit(".", 1)[0] + ".255"):
                        try:
                            s.sendto(msg, (dst, DISC_PORT))
                        except Exception:
                            pass
                    s.close()
            except Exception:
                pass
            time.sleep(2)

    @classmethod
    def recv_loop(cls):
        while True:
            try:
                s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                s.bind(("", DISC_PORT))
                while True:
                    data, addr = s.recvfrom(512)
                    cls.handle(data.decode("utf-8", "ignore"), addr[0])
            except Exception:
                time.sleep(3)

    @classmethod
    def handle(cls, msg, frm):
        f = msg.split("|")
        if len(f) < 4 or f[0] != TAG:
            return
        ip, me = f[1], local_ip()
        if ip == me or frm == me:
            return
        try:
            count = int(f[2])
        except ValueError:
            return
        cls.peers[ip] = {"ip": ip, "count": count, "role": f[3], "_seen": now_ms()}
        if count <= 0:
            return
        if store.is_follower():
            lost = now_ms() - Sync.last_ok > 20000
            if lost and ip != store.master() and f[3] != "follower":
                store.set_role("follower", ip)
            return
        if store.role() != "auto" or store.all():
            return
        store.set_role("follower", ip)
        Player.command(type="reload")


def peers_list():
    t = now_ms()
    return [{k: v for k, v in o.items() if k != "_seen"} for o in list(Discovery.peers.values()) if t - o["_seen"] < 15000]


# ------------------------------------------------------------------ web server

def status():
    off = store.disabled()
    vids = []
    for n in store.all():
        f = store.file(n)
        vids.append({"name": n, "size": os.path.getsize(f) if f and os.path.exists(f) else 0,
                     "on": n not in off, "dur": store.dur(n)})
    du = shutil.disk_usage(store.dir())
    return {
        "videos": vids, "playing": Player.current, "visible": Player.visible(),
        "mute": store.muted(), "watchdog": store.watchdog(), "fit": store.fit(),
        "url": panel_url(), "free": du.free, "total": du.total, "device": device_name(),
        "uptime": now_ms(), "role": "follower" if store.is_follower() else "main",
        "ver": f"Windows 1.0.{BUILD}", "verCode": BUILD, "master": store.master(),
        "syncState": Sync.state, "masterOnline": Sync.online(), "following": Sync.following,
        "peers": peers_list(), "me": local_ip() or "", "followers": Followers.list(),
    }


MIME = {".mp4": "video/mp4", ".m4v": "video/mp4", ".webm": "video/webm", ".mov": "video/quicktime",
        ".mkv": "video/x-matroska", ".avi": "video/x-msvideo", ".3gp": "video/3gpp", ".ts": "video/mp2t"}


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def send_bytes(self, code, ctype, b, extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Connection", "close")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(b)
        self.close_connection = True

    def text(self, code, t):
        self.send_bytes(code, "text/plain; charset=utf-8", t.encode("utf-8"))

    def js(self, o):
        self.send_bytes(200, "application/json; charset=utf-8", json.dumps(o, ensure_ascii=False).encode("utf-8"))

    def send_file(self, path, ctype, ranged=False):
        size = os.path.getsize(path)
        start, end = 0, size - 1
        rng = self.headers.get("Range") if ranged else None
        code = 200
        if rng and rng.startswith("bytes="):
            a, _, b = rng[6:].split(",")[0].partition("-")
            try:
                if a:
                    start = int(a)
                    end = int(b) if b else size - 1
                else:
                    start = max(0, size - int(b))
                end = min(end, size - 1)
                code = 206
            except ValueError:
                start, end = 0, size - 1
        if start > end:
            self.send_response(416)
            self.send_header("Content-Range", f"bytes */{size}")
            self.send_header("Content-Length", "0")
            self.end_headers()
            return
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-store")
        if code == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if self.command == "HEAD":
            return
        left = end - start + 1
        with open(path, "rb") as f:
            f.seek(start)
            while left > 0:
                b = f.read(min(256 * 1024, left))
                if not b:
                    break
                try:
                    self.wfile.write(b)
                except (ConnectionError, OSError):
                    return
                left -= len(b)

    def parse(self):
        u = urllib.parse.urlsplit(self.path)
        q = dict(urllib.parse.parse_qsl(u.query, keep_blank_values=True))
        return u.path, q

    def body(self, limit=1_000_000):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(min(n, limit)) if n > 0 else b""

    def is_local(self):
        return self.client_address[0] in ("127.0.0.1", "::1")

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        try:
            self.route_get()
        except (ConnectionError, OSError):
            pass
        except Exception as e:
            log("GET", self.path, e)
            try:
                self.text(500, str(e))
            except Exception:
                pass

    def do_POST(self):
        try:
            self.route_post()
        except (ConnectionError, OSError):
            pass
        except Exception as e:
            log("POST", self.path, e)
            try:
                self.text(500, str(e))
            except Exception:
                pass

    def route_get(self):
        path, q = self.parse()
        if path in ("/", "/index.html"):
            with open(res("panel.html"), "rb") as f:
                return self.send_bytes(200, "text/html; charset=utf-8", f.read())
        if path == "/play":
            with open(res("play.html"), "rb") as f:
                return self.send_bytes(200, "text/html; charset=utf-8", f.read())
        if path == "/api/status":
            return self.js(status())
        if path == "/api/sync":
            ip = self.client_address[0]
            Followers.seen(ip, q)
            off = store.disabled()
            vids = []
            for n in store.all():
                f = store.file(n)
                vids.append({"name": n, "size": os.path.getsize(f) if os.path.exists(f) else 0, "on": n not in off})
            return self.js({"t": now_ms(), "playing": Player.current, "pos": Player.position_now(),
                            "isPlaying": Player.playing, "cal": Followers.cal(ip), "mute": store.muted(),
                            "fit": store.fit(), "follow": True, "videos": vids})
        if path in ("/dl", "/v"):
            f = store.file(q.get("name", ""))
            if not f or not os.path.exists(f):
                return self.text(404, "no file")
            ctype = MIME.get(os.path.splitext(f)[1].lower(), "application/octet-stream") if path == "/v" else "application/octet-stream"
            return self.send_file(f, ctype, ranged=True)
        if path == "/thumb":
            t = store.thumb_path(q.get("name", ""))
            if not t or not store.has_thumb(q.get("name", "")):
                return self.text(404, "no thumb")
            return self.send_file(t, "image/jpeg")
        if path == "/api/pstate" and self.is_local():
            return self.js(self.pstate(q))
        self.text(404, "not found")

    def pstate(self, q):
        """Polled by the on-screen page every 200 ms: it reports what it plays and gets its instructions."""
        t = now_ms()
        Player.last_poll = t
        cur = q.get("cur") or None
        pos = int(float(q.get("pos") or 0))
        playing = q.get("playing") == "1"
        Player.current = cur
        if playing and pos != Player.last_pos_seen:
            Player.last_progress = t
            Player.ever_played = True
        Player.last_pos_seen = pos
        Player.pos, Player.pos_at, Player.playing = pos, t, playing
        Player.dur = int(float(q.get("dur") or 0))
        o = {"seq": Player.seq, "cmd": Player.cmd, "list": store.playlist(), "mute": store.muted(),
             "fit": store.fit(), "url": panel_url(), "follower": store.is_follower(), "master": store.master(),
             "dir": "s" if store.is_follower() else "o"}
        fl = Sync.follow
        if store.is_follower() and fl and Sync.online():
            name, mpos, ref, _ = fl
            if os.path.exists(store.file(name) or ""):
                o["follow"] = {"name": name, "target": mpos + (t - ref)}
        need = next((n for n in store.all() if not store.has_thumb(n) or not store.dur(n)), None)
        if need:
            o["needThumb"] = need
        return o

    def route_post(self):
        path, q = self.parse()
        name = q.get("name", "")
        if path == "/api/upload":
            return self.upload(name)
        if path == "/api/putthumb" and self.is_local():
            data = self.body(5_000_000)
            t = store.thumb_path(name)
            if t and os.path.exists(store.file(name) or ""):
                if data:
                    with open(t, "wb") as f:
                        f.write(data)
                else:
                    open(t, "wb").close()
                store.set_dur(name, float(q.get("dur") or 0))
            return self.js({"ok": True})
        if path == "/api/exit" and self.is_local():
            Player.pause_until = time.time() + 600
            self.js({"ok": True})
            close_window()
            return
        if path == "/api/quit" and self.is_local():
            self.js({"ok": True})
            threading.Timer(0.3, lambda: os._exit(0)).start()
            return
        body = self.body()
        if path == "/api/delete":
            store.delete(name)
            Followers.forget_video(name)
            Player.command(type="reload")
        elif path == "/api/enable":
            store.set_enabled(name, q.get("on") == "1")
            Player.command(type="reload")
        elif path == "/api/order":
            store.set_order(json.loads(body.decode("utf-8") or "[]"))
            Player.command(type="reload")
        elif path == "/api/play":
            if name in store.all():
                store.set_enabled(name, True)
            Player.command(type="play", name=name)
        elif path == "/api/next":
            Player.command(type="next")
        elif path == "/api/settings":
            kv = {}
            if "mute" in q:
                kv["mute"] = q["mute"] == "1"
            if "watchdog" in q:
                kv["watchdog"] = q["watchdog"] == "1"
            if "fit" in q:
                kv["fit"] = "fill" if q["fit"] == "fill" else "fit"
            if kv:
                store.p.put(**kv)
            if "role" in q:
                store.set_role(q["role"], q.get("master", ""))
                Player.command(type="reload")
            else:
                Player.command(type="settings")
        elif path == "/api/addfollower":
            ip, me = q.get("ip", "").strip(), local_ip()
            if not ip or not me:
                return self.text(400, "חסרה כתובת")
            if ip == me:
                return self.text(400, "זו הכתובת של המכשיר הזה")
            err = post(f"http://{ip}:{PORT}/api/settings?role=follower&master={me}")
            if err:
                return self.text(502, f"לא הצלחתי להתחבר ל-{ip}. ודא שהאפליקציה מותקנת ופתוחה בו.")
            Followers.add(ip)
        elif path == "/api/cal":
            try:
                d = int(q.get("d", "0"))
            except ValueError:
                d = 0
            Followers.add_cal(q.get("ip", ""), d)
        elif path == "/api/fmode":
            Followers.set(q.get("ip", ""), "mode", "own" if q.get("mode") == "own" else "sync")
        elif path == "/api/flabel":
            Followers.set(q.get("ip", ""), "label", q.get("label", "").strip()[:40])
        elif path == "/api/flist":
            names = [n for n in json.loads(body.decode("utf-8") or "[]") if os.path.exists(store.file(n) or "")]
            Followers.set(q.get("ip", ""), "list", names)
        elif path == "/api/removefollower":
            ip = q.get("ip", "").strip()
            post(f"http://{ip}:{PORT}/api/settings?role=main")
            Followers.remove(ip)
        elif path == "/api/restart":
            if window is None:
                Player.restart_flag = True
            else:
                Player.command(type="restart")
        else:
            return self.text(404, "not found")
        self.js(status())

    def upload(self, raw):
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0:
            return self.text(411, "length required")
        d = store.dir()
        if n > shutil.disk_usage(d).free - 200 * 1024 * 1024:
            return self.text(507, "אין מספיק מקום במחשב")
        name = store.unique(raw)
        part, fin = os.path.join(d, name + ".part"), os.path.join(d, name)
        got = 0
        with open(part, "wb") as f:
            while got < n:
                b = self.rfile.read(min(256 * 1024, n - got))
                if not b:
                    break
                f.write(b)
                got += len(b)
        if got != n:
            os.remove(part)
            return self.text(400, "upload interrupted")
        os.replace(part, fin)
        store.add_to_end(name)
        Player.command(type="reload")
        r = status()
        r["uploaded"] = name
        self.js(r)


class Server(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = os.name != "nt"  # on Windows SO_REUSEADDR would let two copies share the port


# ------------------------------------------------------------------ windows integration

def keep_awake_loop():
    ES_CONTINUOUS, ES_SYSTEM, ES_DISPLAY = 0x80000000, 0x00000001, 0x00000002
    while True:
        try:
            ctypes.windll.kernel32.SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM | ES_DISPLAY)
        except Exception:
            pass
        time.sleep(30)


def installed_path():
    return os.path.join(os.path.dirname(BASE), EXE_NAME)


def set_autostart(path):
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run", 0,
                            winreg.KEY_SET_VALUE) as k:
            winreg.SetValueEx(k, "ComPhoneTVLoopPlayer", 0, winreg.REG_SZ, f'"{path}"')
    except Exception as e:
        log("autostart", e)


def install_self():
    """Runs from a fixed folder and starts with Windows. A newer download replaces the running copy."""
    if not getattr(sys, "frozen", False):
        return
    me, target = os.path.abspath(sys.executable), installed_path()
    if os.path.normcase(me) == os.path.normcase(target):
        set_autostart(target)
        return
    try:
        DIRECT.open(urllib.request.Request(f"http://127.0.0.1:{PORT}/api/quit", data=b"", method="POST"), timeout=2)
    except Exception:
        pass
    for _ in range(40):
        try:
            shutil.copyfile(me, target)
            break
        except Exception:
            time.sleep(0.5)
    else:
        set_autostart(me)
        return
    set_autostart(target)
    subprocess.Popen([target, "--relaunch"], close_fds=True)
    os._exit(0)


def relaunch():
    exe = sys.executable if getattr(sys, "frozen", False) else sys.executable
    args = [exe, "--relaunch"] if getattr(sys, "frozen", False) else [exe, os.path.abspath(__file__), "--relaunch"]
    log("relaunch")
    subprocess.Popen(args, close_fds=True)
    os._exit(0)


def message(text):
    try:
        ctypes.windll.user32.MessageBoxW(0, text, "ComPhone לופ", 0x40)
    except Exception:
        pass


# ------------------------------------------------------------------ window

window = None


def close_window():
    w = window
    if w is not None:
        try:
            w.destroy()
        except Exception:
            pass


def health_loop():
    """Restarts the player if the page stops answering or the picture stops moving."""
    time.sleep(25)
    while True:
        time.sleep(5)
        if window is None:
            continue
        t = now_ms()
        if Player.last_poll and t - Player.last_poll > 20000:
            log("page not responding -> relaunch")
            relaunch()
        if Player.ever_played and store.playlist() and t - Player.last_progress > 45000:
            log("picture frozen -> relaunch")
            relaunch()


def main():
    install_self()
    relaunching = "--relaunch" in sys.argv
    server = None
    for _ in range(60 if relaunching else 4):
        try:
            server = Server(("0.0.0.0", PORT), Handler)
            break
        except OSError:
            time.sleep(0.5)
    if server is None:
        message("הנגן כבר פועל במחשב הזה, או שתוכנה אחרת תופסת את פורט 8080.")
        return
    threading.Thread(target=server.serve_forever, daemon=True).start()
    for fn in (keep_awake_loop, Sync.loop, Discovery.send_loop, Discovery.recv_loop, health_loop):
        threading.Thread(target=fn, daemon=True).start()
    log("started build", BUILD, panel_url())

    os.environ["WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"] = "--autoplay-policy=no-user-gesture-required"
    import webview

    global window
    Player.last_poll = 0
    Player.last_progress = now_ms()
    window = webview.create_window("ComPhone לופ", f"http://127.0.0.1:{PORT}/play", fullscreen=True,
                                   background_color="#000000", focus=True)
    webview.start(private_mode=False, storage_path=os.path.join(BASE, "webview"))
    window = None

    # Window closed (3x Esc, Alt+F4): the panel keeps working; the player comes back after the pause
    # (10 minutes after 3x Esc, 20 seconds otherwise), or right away on "restart player" from the panel.
    if Player.pause_until < time.time():
        Player.pause_until = time.time() + 20
    while True:
        if Player.restart_flag or (store.watchdog() and time.time() > Player.pause_until):
            relaunch()
        time.sleep(1)


if __name__ == "__main__":
    main()
