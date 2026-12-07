package com.comphone.tvloop;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

/** Keeps the web panel running, holds wake/wifi locks and brings the player back if it leaves the screen. */
public class LoopService extends Service {
    private static final String CH = "loop";
    private static volatile long pauseUntil = 0;

    private WebServer web;
    private SyncClient sync;
    private Discovery disc;
    private PowerManager.WakeLock cpuLock;
    private WifiManager.WifiLock wifiLock;
    private final Handler h = new Handler(Looper.getMainLooper());

    public static void start(Context c) {
        Intent i = new Intent(c, LoopService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Throwable ignored) {
        }
    }

    public static void pauseWatchdog(long ms) { pauseUntil = SystemClock.elapsedRealtime() + ms; }

    @Override
    public void onCreate() {
        super.onCreate();
        goForeground();
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tvloop:cpu");
        cpuLock.setReferenceCounted(false);
        cpuLock.acquire();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "tvloop:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
        web = new WebServer(this);
        web.start();
        sync = new SyncClient(this);
        sync.start();
        disc = new Discovery(this);
        disc.start();
        h.postDelayed(watchdog, 10_000);
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CH, "נגן לופ", NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CH);
        } else {
            b = new Notification.Builder(this);
        }
        Notification n = b.setContentTitle("ComPhone לופ פועל")
                .setContentText("פנל ניהול: " + Store.panelUrl())
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(1, n);
        }
    }

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            Store s = Store.get(LoopService.this);
            boolean paused = SystemClock.elapsedRealtime() < pauseUntil;
            if (s.watchdog() && !paused && !MainActivity.visible && Player.canLaunchFromBackground(LoopService.this)) {
                wakeScreen();
                Player.launch(LoopService.this);
            }
            h.postDelayed(this, 10_000);
        }
    };

    @SuppressWarnings("deprecation")
    private void wakeScreen() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            boolean on = Build.VERSION.SDK_INT >= 20 ? pm.isInteractive() : pm.isScreenOn();
            if (on) return;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                    | PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvloop:screen");
            wl.acquire(5_000);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        start(getApplicationContext());
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (web != null) web.stop();
        if (sync != null) sync.stop();
        if (disc != null) disc.stop();
        try { if (cpuLock != null) cpuLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null) wifiLock.release(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
