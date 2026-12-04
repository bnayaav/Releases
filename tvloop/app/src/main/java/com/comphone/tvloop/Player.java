package com.comphone.tvloop;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;

/** Bridge from the web panel / service to the on-screen player activity. */
public final class Player {
    public static volatile String current;
    /** Last sampled playback position (ms) and when it was sampled (elapsedRealtime). */
    public static volatile long posMs, posAt, durMs;
    public static volatile boolean playing;

    /** Position right now, extrapolated from the last sample. */
    public static long positionNow() {
        long p = posMs;
        if (playing) p += android.os.SystemClock.elapsedRealtime() - posAt;
        if (durMs > 0 && p > durMs) p = durMs;
        return p;
    }

    public static void follow(String name, long pos, long localRef, boolean masterPlaying) {
        run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.follow(name, pos, localRef, masterPlaying); });
    }

    private Player() {}

    private static boolean run(Runnable r) {
        MainActivity a = MainActivity.instance;
        if (a == null || a.isFinishing()) return false;
        a.runOnUiThread(r);
        return true;
    }

    public static void reload(Context c) {
        if (!run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.reloadPlaylist(); })) launch(c);
    }

    public static void playNow(Context c, String name) {
        if (!run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.playByName(name); })) {
            MainActivity.pendingName = name;
            launch(c);
        }
    }

    /** Follower in "own content" mode: play our own list independently at normal speed. */
    public static void ownLoop(Context c) {
        run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.stopFollowing(); });
    }

    public static void next(Context c) {
        run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.playNext(); });
    }

    public static void applySettings(Context c) {
        run(() -> { MainActivity a = MainActivity.instance; if (a != null) a.applySettings(); });
    }

    public static void restart(Context c) {
        MainActivity a = MainActivity.instance;
        if (a != null) a.runOnUiThread(a::finish);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> launch(c), 800);
    }

    public static boolean canLaunchFromBackground(Context c) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || Settings.canDrawOverlays(c);
    }

    public static void launch(Context c) {
        try {
            Intent i = new Intent(c, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            c.startActivity(i);
        } catch (Throwable ignored) {
        }
    }
}
