package com.comphone.tvloop;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Runs on a follower device: mirrors the main device's videos and keeps playback
 * aligned with it (same video, same moment).
 */
public final class SyncClient {
    private final Context ctx;
    private final Store store;
    private volatile boolean running;

    /** Clock offset: masterClock = localClock + offset. Best (lowest RTT) recent sample wins. */
    private long offset = 0;
    private final java.util.ArrayDeque<long[]> samples = new java.util.ArrayDeque<>(); // {rtt, offset}

    public static volatile String state = "";
    public static volatile long lastOk = 0;
    public static volatile boolean following = true;

    private final Object dlLock = new Object();
    private volatile boolean downloading;

    public SyncClient(Context c) {
        ctx = c.getApplicationContext();
        store = Store.get(ctx);
    }

    public void start() {
        if (running) return;
        running = true;
        Thread t = new Thread(this::loop, "sync");
        t.setDaemon(true);
        t.start();
    }

    public void stop() { running = false; }

    public static boolean masterOnline() { return SystemClock.elapsedRealtime() - lastOk < 6000; }

    private void loop() {
        while (running) {
            long sleep = 1000;
            try {
                if (store.isFollower()) {
                    tick();
                    sleep = 300;
                } else {
                    state = "";
                    samples.clear();
                    sleep = 3000;
                }
            } catch (Throwable e) {
                state = "אין חיבור למכשיר הראשי (" + store.master() + ")";
            }
            try { Thread.sleep(sleep); } catch (InterruptedException ignored) {}
        }
    }

    private String base() { return "http://" + store.master() + ":" + Store.PORT; }

    private void tick() throws Exception {
        String q = "?dev=" + enc(Build.MANUFACTURER + " " + Build.MODEL)
                + "&playing=" + enc(Player.current == null ? "" : Player.current)
                + "&state=" + enc(state);
        long t0 = SystemClock.elapsedRealtime();
        JSONObject j = new JSONObject(new String(get(base() + "/api/sync" + q, 2500), "UTF-8"));
        long t1 = SystemClock.elapsedRealtime();
        long rtt = t1 - t0;
        long sampleOffset = j.getLong("t") + rtt / 2 - t1;
        // Keep the last 40 samples (~12s); trust the one with the lowest round trip.
        samples.addLast(new long[]{rtt, sampleOffset});
        while (samples.size() > 40) samples.removeFirst();
        long best = Long.MAX_VALUE;
        for (long[] sm : samples) if (sm[0] < best) { best = sm[0]; offset = sm[1]; }
        lastOk = t1;

        // Mirror settings.
        boolean mute = j.optBoolean("mute", false);
        String fit = j.optString("fit", "fit");
        if (mute != store.muted() || !fit.equals(store.fit())) {
            store.setMuted(mute);
            store.setFit(fit);
            Player.applySettings(ctx);
        }

        // Mirror the video list.
        JSONArray vids = j.getJSONArray("videos");
        List<String> order = new ArrayList<>();
        Set<String> off = new HashSet<>();
        List<JSONObject> missing = new ArrayList<>();
        for (int i = 0; i < vids.length(); i++) {
            JSONObject v = vids.getJSONObject(i);
            String n = v.getString("name");
            order.add(n);
            if (!v.optBoolean("on", true)) off.add(n);
            File f = store.file(n);
            if (f == null || !f.exists() || f.length() != v.optLong("size", -1)) missing.add(v);
        }
        boolean changed = false;
        for (String n : store.all()) {
            if (!order.contains(n)) { store.delete(n); changed = true; }
        }
        List<String> expected = new ArrayList<>();
        for (String n : order) { File f = store.file(n); if (f != null && f.exists()) expected.add(n); }
        if (!expected.equals(store.all()) || !off.equals(store.disabled())) changed = true;
        store.setOrder(order);
        store.setDisabledAll(off);
        if (changed) Player.reload(ctx);

        if (!missing.isEmpty()) {
            String now = j.isNull("playing") || !j.optBoolean("follow", true) ? "" : j.optString("playing");
            // What the main screen shows right now first, then smallest first so screens fill up fast.
            java.util.Collections.sort(missing, (a, b) -> {
                boolean ca = now.equals(a.optString("name")), cb = now.equals(b.optString("name"));
                if (ca != cb) return ca ? -1 : 1;
                long x = a.optLong("size"), y = b.optLong("size"); return x < y ? -1 : (x == y ? 0 : 1);
            });
            startDownloads(missing, order.size());
        } else if (!downloading) {
            state = "מסונכרן";
        }

        // Follow playback.
        String playing = j.isNull("playing") ? null : j.getString("playing");
        following = j.optBoolean("follow", true);
        if (!following) {
            Player.ownLoop(ctx);
        } else if (playing != null) {
            long pos = j.getLong("pos");
            // local time at which master was at `pos`, shifted by this screen's manual calibration
            long localRef = j.getLong("t") - offset - j.optLong("cal", 0);
            Player.follow(playing, pos, localRef, j.optBoolean("isPlaying", true));
        }
    }

    private void startDownloads(List<JSONObject> missing, int total) {
        synchronized (dlLock) {
            if (downloading) return;
            downloading = true;
        }
        Thread t = new Thread(() -> {
            try {
                int done = total - missing.size();
                for (JSONObject v : missing) {
                    if (!store.isFollower()) break;
                    String n = v.optString("name");
                    long size = v.optLong("size", 0);
                    download(n, size, done + 1, total);
                    done++;
                    Player.reload(ctx);
                }
                state = "מסונכרן";
            } catch (Throwable e) {
                state = "הורדה נכשלה, מנסה שוב…";
            } finally {
                downloading = false;
            }
        }, "sync-dl");
        t.setDaemon(true);
        t.start();
    }

    private void download(String name, long size, int idx, int total) throws Exception {
        String clean = Store.clean(name);
        File part = new File(store.dir(), clean + ".part");
        File fin = new File(store.dir(), clean);
        HttpURLConnection c = (HttpURLConnection) new URL(base() + "/dl?name=" + enc(name)).openConnection();
        c.setConnectTimeout(5000);
        c.setReadTimeout(30_000);
        try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part)) {
            byte[] buf = new byte[256 * 1024];
            long got = 0, lastUi = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                out.write(buf, 0, r);
                got += r;
                long now = SystemClock.elapsedRealtime();
                if (now - lastUi > 500) {
                    lastUi = now;
                    int pct = size > 0 ? (int) (got * 100 / size) : 0;
                    state = "מוריד סרטון " + idx + " מתוך " + total + " · " + pct + "%";
                }
            }
            out.getFD().sync();
            if (size > 0 && got != size) throw new Exception("short download");
        } catch (Exception e) {
            part.delete();
            throw e;
        } finally {
            c.disconnect();
        }
        if (fin.exists()) fin.delete();
        if (!part.renameTo(fin)) { part.delete(); throw new Exception("rename failed"); }
    }

    private static byte[] get(String url, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setUseCaches(false);
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) > 0) b.write(buf, 0, r);
            return b.toByteArray();
        } finally {
            c.disconnect();
        }
    }

    /** Fire-and-check POST used by the main device to (un)enrol a follower. */
    public static String post(String url) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.getOutputStream().close();
            int code = c.getResponseCode();
            c.disconnect();
            return code == 200 ? null : "HTTP " + code;
        } catch (Exception e) {
            return e.getClass().getSimpleName();
        }
    }

    private static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return ""; }
    }
}
