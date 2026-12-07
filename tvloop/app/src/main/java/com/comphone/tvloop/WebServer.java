package com.comphone.tvloop;

import android.content.Context;
import android.os.Build;
import android.os.StatFs;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tiny HTTP server: serves the control panel and its JSON API. */
public final class WebServer {
    private final Context ctx;
    private final Store store;
    private final ExecutorService pool = Executors.newFixedThreadPool(6);
    private volatile ServerSocket ss;
    private volatile boolean running;

    public WebServer(Context c) {
        ctx = c.getApplicationContext();
        store = Store.get(ctx);
        Followers.init(ctx);
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new java.net.InetSocketAddress(Store.PORT));
                    while (running) {
                        Socket s = ss.accept();
                        pool.execute(() -> handle(s));
                    }
                } catch (IOException e) {
                    try { if (ss != null) ss.close(); } catch (IOException ignored) {}
                    try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
                }
            }
        }, "web");
        t.setDaemon(true);
        t.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (IOException ignored) {}
    }

    // ---------------------------------------------------------------- request handling

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(120_000);
            InputStream in = new BufferedInputStream(sock.getInputStream(), 65536);
            OutputStream out = sock.getOutputStream();
            String head = readHead(in);
            if (head == null) return;
            String[] lines = head.split("\r\n");
            String[] rl = lines[0].split(" ");
            if (rl.length < 2) return;
            String method = rl[0].toUpperCase(Locale.ROOT);
            String target = rl[1];
            Map<String, String> h = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) h.put(lines[i].substring(0, c).trim().toLowerCase(Locale.ROOT), lines[i].substring(c + 1).trim());
            }
            String path = target;
            Map<String, String> q = new HashMap<>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String kv : target.substring(qi + 1).split("&")) {
                    int e = kv.indexOf('=');
                    if (e > 0) q.put(dec(kv.substring(0, e)), dec(kv.substring(e + 1)));
                }
            }
            long len = 0;
            try { len = Long.parseLong(opt(h, "content-length", "0")); } catch (NumberFormatException ignored) {}
            String remote = sock.getInetAddress() == null ? "" : sock.getInetAddress().getHostAddress();
            route(method, path, q, h, len, in, out, remote);
        } catch (Throwable ignored) {
        }
    }

    private void route(String m, String path, Map<String, String> q, Map<String, String> h, long len,
                       InputStream in, OutputStream out, String remote) throws Exception {
        switch (path) {
            case "/api/sync": {
                Followers.seen(remote, q);
                JSONObject o = new JSONObject();
                o.put("t", android.os.SystemClock.elapsedRealtime());
                o.put("playing", Player.current == null ? JSONObject.NULL : Player.current);
                o.put("pos", Player.positionNow());
                o.put("isPlaying", Player.playing);
                o.put("cal", Followers.cal(remote));
                o.put("mute", store.muted());
                o.put("fit", store.fit());
                JSONObject conf = Followers.get(remote);
                boolean own = false; // separate content is managed on each screen's own panel
                o.put("follow", !own);
                JSONArray vids = new JSONArray();
                if (own) {
                    JSONArray l = conf.optJSONArray("list");
                    for (int i = 0; l != null && i < l.length(); i++) {
                        String n = l.optString(i);
                        File f = store.file(n);
                        if (f == null || !f.exists()) continue;
                        JSONObject v = new JSONObject();
                        v.put("name", n);
                        v.put("size", f.length());
                        v.put("on", true);
                        vids.put(v);
                    }
                } else {
                    Set<String> off = store.disabled();
                    for (String n : store.all()) {
                        File f = store.file(n);
                        JSONObject v = new JSONObject();
                        v.put("name", n);
                        v.put("size", f != null ? f.length() : 0);
                        v.put("on", !off.contains(n));
                        vids.put(v);
                    }
                }
                o.put("videos", vids);
                sendJson(out, o);
                return;
            }
            case "/dl": {
                File f = store.file(q.get("name"));
                if (f == null || !f.exists()) { sendText(out, 404, "no file"); return; }
                sendFile(out, f, "application/octet-stream");
                return;
            }
            case "/":
            case "/index.html":
                sendBytes(out, 200, "text/html; charset=utf-8", asset("panel.html"));
                return;
            case "/api/status":
                sendJson(out, status());
                return;
            case "/thumb": {
                File t = store.thumb(q.get("name"));
                if (t == null) { sendText(out, 404, "no thumb"); return; }
                sendFile(out, t, "image/jpeg");
                return;
            }
            case "/api/upload":
                if (!"POST".equals(m)) break;
                upload(q.get("name"), len, in, out);
                return;
        }
        if (!"POST".equals(m)) { sendText(out, 404, "not found"); return; }

        String body = new String(readBody(in, Math.min(len, 1_000_000)), java.nio.charset.Charset.forName("UTF-8"));
        String name = q.get("name");
        switch (path) {
            case "/api/delete":
                store.delete(name);
                Followers.forgetVideo(name);
                Player.reload(ctx);
                break;
            case "/api/enable":
                store.setEnabled(name, "1".equals(q.get("on")));
                Player.reload(ctx);
                break;
            case "/api/order": {
                JSONArray a = new JSONArray(body);
                List<String> o = new ArrayList<>();
                for (int i = 0; i < a.length(); i++) o.add(a.getString(i));
                store.setOrder(o);
                Player.reload(ctx);
                break;
            }
            case "/api/play":
                Player.playNow(ctx, name);
                break;
            case "/api/next":
                Player.next(ctx);
                break;
            case "/api/settings":
                if (q.containsKey("mute")) store.setMuted("1".equals(q.get("mute")));
                if (q.containsKey("watchdog")) store.setWatchdog("1".equals(q.get("watchdog")));
                if (q.containsKey("fit")) store.setFit(q.get("fit"));
                if (q.containsKey("role")) {
                    store.setRole(q.get("role"), opt(q, "master", ""));
                    Player.reload(ctx);
                }
                Player.applySettings(ctx);
                break;
            case "/api/addfollower": {
                String ip = opt(q, "ip", "").trim();
                String me = Store.ip();
                if (ip.isEmpty() || me == null) { sendText(out, 400, "חסרה כתובת"); return; }
                if (ip.equals(me)) { sendText(out, 400, "זו הכתובת של המכשיר הזה"); return; }
                String err = SyncClient.post("http://" + ip + ":" + Store.PORT + "/api/settings?role=follower&master=" + me);
                if (err != null) { sendText(out, 502, "לא הצלחתי להתחבר ל-" + ip + ". ודא שהאפליקציה מותקנת ופתוחה בו."); return; }
                Followers.add(ip);
                break;
            }
            case "/api/cal": {
                int d = 0;
                try { d = Integer.parseInt(opt(q, "d", "0")); } catch (NumberFormatException ignored) {}
                Followers.addCal(opt(q, "ip", ""), d);
                break;
            }
            case "/api/fmode": {
                Followers.set(opt(q, "ip", ""), "mode", "own".equals(q.get("mode")) ? "own" : "sync");
                break;
            }
            case "/api/flabel": {
                String l = opt(q, "label", "").trim();
                Followers.set(opt(q, "ip", ""), "label", l.length() > 40 ? l.substring(0, 40) : l);
                break;
            }
            case "/api/flist": {
                JSONArray a = new JSONArray(body);
                JSONArray clean = new JSONArray();
                for (int i = 0; i < a.length(); i++) {
                    File f = store.file(a.getString(i));
                    if (f != null && f.exists()) clean.put(f.getName());
                }
                Followers.set(opt(q, "ip", ""), "list", clean);
                break;
            }
            case "/api/removefollower": {
                String ip = opt(q, "ip", "").trim();
                SyncClient.post("http://" + ip + ":" + Store.PORT + "/api/settings?role=main");
                Followers.remove(ip);
                break;
            }
            case "/api/restart":
                Player.restart(ctx);
                break;
            default:
                sendText(out, 404, "not found");
                return;
        }
        sendJson(out, status());
    }

    private void upload(String rawName, long len, InputStream in, OutputStream out) throws Exception {
        if (len <= 0) { sendText(out, 411, "length required"); return; }
        File base = store.dir();
        StatFs fs = new StatFs(base.getAbsolutePath());
        long free = fs.getAvailableBytes();
        if (len > free - 50L * 1024 * 1024) {
            sendText(out, 507, "אין מספיק מקום במכשיר");
            return;
        }
        String name = store.uniqueName(rawName);
        File part = new File(base, name + ".part");
        long got = 0;
        try (FileOutputStream fo = new FileOutputStream(part)) {
            byte[] buf = new byte[256 * 1024];
            while (got < len) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, len - got));
                if (r < 0) break;
                fo.write(buf, 0, r);
                got += r;
            }
            fo.getFD().sync();
        }
        if (got != len) { part.delete(); sendText(out, 400, "upload interrupted"); return; }
        File fin = new File(base, name);
        if (!part.renameTo(fin)) { part.delete(); sendText(out, 500, "rename failed"); return; }
        store.addToEnd(name);
        store.thumb(name);
        Player.reload(ctx);
        JSONObject r = status();
        r.put("uploaded", name);
        sendJson(out, r);
    }

    private JSONObject status() throws Exception {
        JSONObject o = new JSONObject();
        JSONArray vids = new JSONArray();
        Set<String> off = store.disabled();
        for (String n : store.all()) {
            File f = store.file(n);
            JSONObject v = new JSONObject();
            v.put("name", n);
            v.put("size", f != null ? f.length() : 0);
            v.put("on", !off.contains(n));
            v.put("dur", DurCache.get(store, n));
            vids.put(v);
        }
        o.put("videos", vids);
        o.put("playing", Player.current == null ? JSONObject.NULL : Player.current);
        o.put("visible", MainActivity.visible);
        o.put("mute", store.muted());
        o.put("watchdog", store.watchdog());
        o.put("fit", store.fit());
        o.put("url", Store.panelUrl());
        StatFs fs = new StatFs(store.dir().getAbsolutePath());
        o.put("free", fs.getAvailableBytes());
        o.put("total", fs.getTotalBytes());
        o.put("device", Build.MANUFACTURER + " " + Build.MODEL + " · Android " + Build.VERSION.RELEASE);
        o.put("uptime", android.os.SystemClock.elapsedRealtime());
        o.put("role", store.isFollower() ? "follower" : "main");
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            o.put("ver", pi.versionName);
            o.put("verCode", pi.versionCode);
        } catch (Exception ignored) {}
        o.put("master", store.master());
        o.put("syncState", SyncClient.state);
        o.put("masterOnline", SyncClient.masterOnline());
        o.put("following", SyncClient.following);
        o.put("peers", Discovery.peers());
        o.put("me", Store.ip() == null ? "" : Store.ip());
        o.put("followers", Followers.list());
        return o;
    }

    /** Follower screens known to this main device, with their per-screen configuration. */
    static final class Followers {
        private static final Map<String, JSONObject> m = new java.util.LinkedHashMap<>();
        private static android.content.SharedPreferences prefs;
        private static final String[] PERSIST = {"cal", "mode", "list", "label"};

        static synchronized void init(Context c) {
            if (prefs != null) return;
            prefs = c.getSharedPreferences("followers", Context.MODE_PRIVATE);
            for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
                JSONObject o = blank(e.getKey());
                try {
                    Object v = e.getValue();
                    if (v instanceof Integer) o.put("cal", (Integer) v);
                    else if (v instanceof String) {
                        JSONObject saved = new JSONObject((String) v);
                        for (String k : PERSIST) if (saved.has(k)) o.put(k, saved.get(k));
                    }
                } catch (Exception ignored) {}
                m.put(e.getKey(), o);
            }
        }

        private static JSONObject blank(String ip) {
            JSONObject o = new JSONObject();
            try {
                o.put("ip", ip); o.put("seen", 0L); o.put("cal", 0);
                o.put("mode", "sync"); o.put("list", new JSONArray()); o.put("label", "");
            } catch (Exception ignored) {}
            return o;
        }

        private static void persist(String ip) {
            JSONObject o = m.get(ip);
            if (o == null || prefs == null) return;
            JSONObject save = new JSONObject();
            try { for (String k : PERSIST) save.put(k, o.get(k)); } catch (Exception ignored) {}
            prefs.edit().remove(ip).putString(ip, save.toString()).apply();
        }

        static synchronized void add(String ip) {
            if (ip == null || ip.isEmpty() || m.containsKey(ip)) return;
            m.put(ip, blank(ip));
            persist(ip);
        }

        static synchronized JSONObject get(String ip) {
            JSONObject o = m.get(ip);
            try { return o == null ? blank(ip) : new JSONObject(o.toString()); } catch (Exception e) { return blank(ip); }
        }

        static synchronized int cal(String ip) {
            JSONObject o = m.get(ip);
            return o == null ? 0 : o.optInt("cal", 0);
        }

        static synchronized void addCal(String ip, int delta) {
            add(ip);
            JSONObject o = m.get(ip);
            int v = Math.max(-2000, Math.min(2000, o.optInt("cal", 0) + delta));
            try { o.put("cal", v); } catch (Exception ignored) {}
            persist(ip);
        }

        static synchronized void set(String ip, String key, Object value) {
            add(ip);
            try { m.get(ip).put(key, value); } catch (Exception ignored) {}
            persist(ip);
        }

        /** Drops a deleted video from every screen's own list. */
        static synchronized void forgetVideo(String name) {
            for (String ip : new ArrayList<>(m.keySet())) {
                JSONArray l = m.get(ip).optJSONArray("list");
                if (l == null) continue;
                JSONArray nl = new JSONArray();
                boolean changed = false;
                for (int i = 0; i < l.length(); i++) {
                    String n = l.optString(i);
                    if (n.equals(name)) changed = true; else nl.put(n);
                }
                if (changed) set(ip, "list", nl);
            }
        }

        static synchronized void remove(String ip) {
            m.remove(ip);
            if (prefs != null) prefs.edit().remove(ip).apply();
        }

        static synchronized void seen(String ip, Map<String, String> q) {
            add(ip);
            JSONObject o = m.get(ip);
            try {
                o.put("seen", android.os.SystemClock.elapsedRealtime());
                o.put("dev", opt(q, "dev", ""));
                o.put("playing", opt(q, "playing", ""));
                o.put("state", opt(q, "state", ""));
            } catch (Exception ignored) {}
        }

        static synchronized JSONArray list() {
            JSONArray a = new JSONArray();
            long now = android.os.SystemClock.elapsedRealtime();
            for (JSONObject o : m.values()) {
                try {
                    JSONObject c = new JSONObject(o.toString());
                    long seen = o.optLong("seen", 0);
                    c.put("online", seen > 0 && now - seen < 8000);
                    c.remove("seen");
                    a.put(c);
                } catch (Exception ignored) {}
            }
            return a;
        }
    }

    /** Caches video durations so status polling stays cheap. */
    static final class DurCache {
        private static final Map<String, Long> m = new HashMap<>();
        static synchronized long get(Store s, String n) {
            File f = s.file(n);
            String key = n + "|" + (f == null ? 0 : f.length());
            Long v = m.get(key);
            if (v == null) { v = s.durationMs(n); m.put(key, v); }
            return v;
        }
    }

    // ---------------------------------------------------------------- io helpers

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int state = 0, c;
        while ((c = in.read()) != -1) {
            b.write(c);
            if (b.size() > 32768) return null;
            if ((state == 0 || state == 2) && c == '\r') state++;
            else if ((state == 1 || state == 3) && c == '\n') state++;
            else state = c == '\r' ? 1 : 0;
            if (state == 4) return b.toString("UTF-8");
        }
        return null;
    }

    private static byte[] readBody(InputStream in, long len) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        long got = 0;
        while (got < len) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, len - got));
            if (r < 0) break;
            b.write(buf, 0, r);
            got += r;
        }
        return b.toByteArray();
    }

    private byte[] asset(String n) throws IOException {
        try (InputStream i = ctx.getAssets().open(n)) {
            return readBody(i, Long.MAX_VALUE);
        }
    }

    static String opt(Map<String, String> m, String k, String def) {
        String v = m.get(k);
        return v == null ? def : v;
    }

    private static String dec(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static void header(OutputStream out, int code, String type, long len) throws IOException {
        String msg = code == 200 ? "OK" : code == 404 ? "Not Found" : "Error";
        String h = "HTTP/1.1 " + code + " " + msg + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Connection: close\r\n\r\n";
        out.write(h.getBytes(java.nio.charset.Charset.forName("UTF-8")));
    }

    private static void sendBytes(OutputStream out, int code, String type, byte[] b) throws IOException {
        header(out, code, type, b.length);
        out.write(b);
        out.flush();
    }

    private static void sendText(OutputStream out, int code, String t) throws IOException {
        sendBytes(out, code, "text/plain; charset=utf-8", t.getBytes(java.nio.charset.Charset.forName("UTF-8")));
    }

    private static void sendJson(OutputStream out, JSONObject o) throws IOException {
        sendBytes(out, 200, "application/json; charset=utf-8", o.toString().getBytes(java.nio.charset.Charset.forName("UTF-8")));
    }

    private static void sendFile(OutputStream out, File f, String type) throws IOException {
        header(out, 200, type, f.length());
        try (FileInputStream i = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int r;
            while ((r = i.read(buf)) > 0) out.write(buf, 0, r);
        }
        out.flush();
    }
}
