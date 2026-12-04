package com.comphone.tvloop;

import android.content.Context;
import android.net.wifi.WifiManager;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Automatic pairing on the local network.
 * Every non-follower device announces itself by UDP broadcast. A device that was never
 * set up by hand and has no videos of its own joins the first announcing device that has videos.
 */
public final class Discovery {
    public static final int PORT = 8089;
    private static final String TAG = "TVLOOP1";

    private final Context ctx;
    private final Store store;
    private volatile boolean running;
    private WifiManager.MulticastLock mlock;

    /** Other screens heard on the network that are not followers: ip -> {ip, count, role, seen}. */
    private static final java.util.Map<String, long[]> peerSeen = new java.util.HashMap<>();
    private static final java.util.Map<String, org.json.JSONObject> peers = new java.util.LinkedHashMap<>();

    public static synchronized org.json.JSONArray peers() {
        org.json.JSONArray a = new org.json.JSONArray();
        long now = android.os.SystemClock.elapsedRealtime();
        for (java.util.Map.Entry<String, org.json.JSONObject> e : peers.entrySet()) {
            long[] t = peerSeen.get(e.getKey());
            if (t != null && now - t[0] < 15_000) a.put(e.getValue());
        }
        return a;
    }

    private static synchronized void notePeer(String ip, int count, String role) {
        try {
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("ip", ip);
            o.put("count", count);
            o.put("role", role);
            peers.put(ip, o);
            peerSeen.put(ip, new long[]{android.os.SystemClock.elapsedRealtime()});
        } catch (Exception ignored) {}
    }

    public Discovery(Context c) {
        ctx = c.getApplicationContext();
        store = Store.get(ctx);
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                mlock = wm.createMulticastLock("tvloop:discovery");
                mlock.setReferenceCounted(false);
                mlock.acquire();
            }
        } catch (Throwable ignored) {
        }
        Thread s = new Thread(this::sendLoop, "disc-send");
        s.setDaemon(true);
        s.start();
        Thread r = new Thread(this::recvLoop, "disc-recv");
        r.setDaemon(true);
        r.start();
    }

    public void stop() {
        running = false;
        try { if (mlock != null) mlock.release(); } catch (Throwable ignored) {}
    }

    private void sendLoop() {
        while (running) {
            try {
                String ip = Store.ip();
                if (ip != null && !store.isFollower()) {
                    String msg = TAG + "|" + ip + "|" + store.all().size() + "|" + store.role();
                    byte[] b = msg.getBytes(StandardCharsets.UTF_8);
                    try (DatagramSocket ds = new DatagramSocket()) {
                        ds.setBroadcast(true);
                        ds.send(new DatagramPacket(b, b.length, InetAddress.getByName("255.255.255.255"), PORT));
                        String subnet = ip.substring(0, ip.lastIndexOf('.')) + ".255";
                        ds.send(new DatagramPacket(b, b.length, InetAddress.getByName(subnet), PORT));
                    }
                }
            } catch (Throwable ignored) {
            }
            try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
        }
    }

    private void recvLoop() {
        while (running) {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(new InetSocketAddress(PORT));
                byte[] buf = new byte[512];
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    handle(new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8),
                            p.getAddress().getHostAddress());
                }
            } catch (Throwable e) {
                try { Thread.sleep(3000); } catch (InterruptedException ignored) {}
            }
        }
    }

    private void handle(String msg, String from) {
        String[] f = msg.split("\\|");
        if (f.length < 4 || !TAG.equals(f[0])) return;
        String ip = f[1];
        String me = Store.ip();
        if (ip.equals(me) || from.equals(me)) return;
        int count;
        try { count = Integer.parseInt(f[2]); } catch (NumberFormatException e) { return; }
        notePeer(ip, count, f[3]);
        if (count <= 0) return;
        // A follower whose main screen changed address (DHCP) follows it to the new one.
        if (store.isFollower()) {
            boolean lost = android.os.SystemClock.elapsedRealtime() - SyncClient.lastOk > 20_000;
            if (lost && !ip.equals(store.master()) && !"follower".equals(f[3])) {
                store.setRole("follower", ip);
            }
            return;
        }
        // Only a device that was never configured by hand and has nothing of its own joins automatically.
        if (!"auto".equals(store.role())) return;
        if (!store.all().isEmpty()) return;
        store.setRole("follower", ip);
        Player.reload(ctx);
    }
}
