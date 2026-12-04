package com.comphone.tvloop;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;

import org.json.JSONArray;

import java.io.File;
import java.io.FileOutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Videos on disk, play order, per-video enable flag and player settings. */
public final class Store {
    public static final int PORT = 8080;
    private static final String P = "tvloop";
    private static final String[] EXT = {".mp4", ".mkv", ".webm", ".mov", ".avi", ".3gp", ".ts", ".m4v"};

    private static Store inst;
    private final Context ctx;
    private final SharedPreferences prefs;
    private final File ownDir, syncDir, ownThumbs, syncThumbs;

    /** Own videos (standalone) and mirrored videos (sync) live apart, so switching never deletes either. */
    public File dir() { return isFollower() ? syncDir : ownDir; }
    private File thumbs() { return isFollower() ? syncThumbs : ownThumbs; }
    private String k(String key) { return isFollower() ? "s_" + key : key; }

    public static synchronized Store get(Context c) {
        if (inst == null) inst = new Store(c.getApplicationContext());
        return inst;
    }

    private Store(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences(P, Context.MODE_PRIVATE);
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        ownDir = new File(base, "videos");
        syncDir = new File(base, "synced");
        ownThumbs = new File(c.getCacheDir(), "thumbs");
        syncThumbs = new File(c.getCacheDir(), "thumbs_sync");
        for (File d : new File[]{ownDir, syncDir, ownThumbs, syncThumbs}) {
            d.mkdirs();
            File[] parts = d.listFiles((dd, n) -> n.endsWith(".part"));
            if (parts != null) for (File f : parts) f.delete();
        }
    }

    public static boolean isVideo(String n) {
        String l = n.toLowerCase();
        for (String e : EXT) if (l.endsWith(e)) return true;
        return false;
    }

    public static String clean(String n) {
        if (n == null) return "";
        n = n.replace("\\", "/");
        n = n.substring(n.lastIndexOf('/') + 1);
        n = n.replaceAll("[\\x00-\\x1F\"*:<>?|]", "_").trim();
        while (n.startsWith(".")) n = n.substring(1);
        if (n.length() > 120) {
            int dot = n.lastIndexOf('.');
            String ext = dot > 0 ? n.substring(dot) : "";
            n = n.substring(0, 120 - ext.length()) + ext;
        }
        return n;
    }

    public synchronized String uniqueName(String n) {
        n = clean(n);
        if (n.isEmpty()) n = "video.mp4";
        if (!isVideo(n)) n = n + ".mp4";
        if (!new File(dir(), n).exists()) return n;
        int dot = n.lastIndexOf('.');
        String base = n.substring(0, dot), ext = n.substring(dot);
        for (int i = 2; ; i++) {
            String c = base + " (" + i + ")" + ext;
            if (!new File(dir(), c).exists()) return c;
        }
    }

    public File file(String name) {
        String n = clean(name);
        if (n.isEmpty()) return null;
        File f = new File(dir(), n);
        return f.getParentFile().equals(dir()) ? f : null;
    }

    /** All videos in panel order (enabled and disabled). */
    public synchronized List<String> all() {
        List<String> onDisk = new ArrayList<>();
        File[] fs = dir().listFiles();
        if (fs != null) for (File f : fs) if (f.isFile() && isVideo(f.getName())) onDisk.add(f.getName());
        Collections.sort(onDisk, String.CASE_INSENSITIVE_ORDER);
        List<String> out = new ArrayList<>();
        for (String n : readArr(k("order"))) if (onDisk.contains(n) && !out.contains(n)) out.add(n);
        for (String n : onDisk) if (!out.contains(n)) out.add(n);
        return out;
    }

    /** Only enabled videos, in order: what the screen plays. */
    public synchronized List<String> playlist() {
        Set<String> off = disabled();
        List<String> out = new ArrayList<>();
        for (String n : all()) if (!off.contains(n)) out.add(n);
        return out;
    }

    public synchronized void setOrder(List<String> names) { writeArr(k("order"), names); }

    public synchronized void addToEnd(String name) {
        List<String> o = all();
        o.remove(name);
        o.add(name);
        setOrder(o);
    }

    public synchronized Set<String> disabled() { return new HashSet<>(readArr(k("disabled"))); }

    public synchronized void setEnabled(String name, boolean on) {
        Set<String> s = disabled();
        if (on) s.remove(name); else s.add(name);
        writeArr(k("disabled"), new ArrayList<>(s));
    }

    public synchronized boolean delete(String name) {
        File f = file(name);
        boolean ok = f != null && f.exists() && f.delete();
        new File(thumbs(), clean(name) + ".jpg").delete();
        List<String> o = all();
        o.remove(name);
        setOrder(o);
        setEnabled(name, true);
        return ok;
    }

    public boolean muted() { return prefs.getBoolean("mute", false); }
    public void setMuted(boolean m) { prefs.edit().putBoolean("mute", m).apply(); }
    public boolean watchdog() { return prefs.getBoolean("watchdog", true); }
    public void setWatchdog(boolean w) { prefs.edit().putBoolean("watchdog", w).apply(); }
    public String role() { return prefs.getString("role", "auto"); }
    public boolean isFollower() { return "follower".equals(role()) && !master().isEmpty(); }
    public String master() { return prefs.getString("master", ""); }
    public void setRole(String role, String master) {
        prefs.edit().putString("role", "follower".equals(role) ? "follower" : "main")
                .putString("master", master == null ? "" : master.trim()).apply();
    }

    public synchronized void setDisabledAll(java.util.Collection<String> names) {
        writeArr(k("disabled"), new ArrayList<>(names));
    }

    public String fit() { return prefs.getString("fit", "fit"); }
    public void setFit(String f) { prefs.edit().putString("fit", "fill".equals(f) ? "fill" : "fit").apply(); }

    public File thumb(String name) {
        File v = file(name);
        if (v == null || !v.exists()) return null;
        File t = new File(thumbs(), v.getName() + ".jpg");
        if (t.exists() && t.lastModified() >= v.lastModified()) return t;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(v.getAbsolutePath());
            long durMs = 0;
            try { durMs = Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)); } catch (Exception ignored) {}
            Bitmap b = r.getFrameAtTime(Math.min(durMs * 1000L / 3, 3_000_000L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (b == null) return null;
            int w = 320, h = Math.max(1, b.getHeight() * w / Math.max(1, b.getWidth()));
            Bitmap s = Bitmap.createScaledBitmap(b, w, h, true);
            try (FileOutputStream o = new FileOutputStream(t)) { s.compress(Bitmap.CompressFormat.JPEG, 80, o); }
            return t;
        } catch (Throwable e) {
            return null;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

    public long durationMs(String name) {
        File v = file(name);
        if (v == null) return 0;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(v.getAbsolutePath());
            return Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Throwable e) {
            return 0;
        } finally {
            try { r.release(); } catch (Throwable ignored) {}
        }
    }

    public static String ip() {
        try {
            String fallback = null;
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        String n = ni.getName();
                        if (n.startsWith("wlan") || n.startsWith("eth")) return a.getHostAddress();
                        if (fallback == null) fallback = a.getHostAddress();
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    public static String panelUrl() {
        String ip = ip();
        return ip == null ? "אין חיבור רשת" : "http://" + ip + ":" + PORT;
    }

    private List<String> readArr(String k) {
        List<String> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(prefs.getString(k, "[]"));
            for (int i = 0; i < a.length(); i++) out.add(a.getString(i));
        } catch (Exception ignored) {}
        return out;
    }

    private void writeArr(String k, List<String> v) {
        JSONArray a = new JSONArray();
        for (String s : v) a.put(s);
        prefs.edit().putString(k, a.toString()).apply();
    }
}
