package com.comphone.tvloop;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Full-screen looping player. Never sleeps while it is on screen. */
public class MainActivity extends Activity {
    public static volatile MainActivity instance;
    public static volatile boolean visible;
    public static volatile String pendingName;

    private final Handler h = new Handler(Looper.getMainLooper());
    private Store store;
    private FillVideoView video;
    private TextView info, center;
    private List<String> list = new ArrayList<>();
    private int idx = -1;
    private int fails = 0;
    private int lastPos = -1, stuckTicks = 0;
    private long lastBack = 0;
    private int backCount = 0;
    private boolean wasStopped = false;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        instance = this;
        store = Store.get(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setKeepScreenOn(true);

        video = new FillVideoView(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        center = new TextView(this);
        center.setTextColor(Color.WHITE);
        center.setGravity(Gravity.CENTER);
        center.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        center.setLineSpacing(0, 1.3f);
        center.setTypeface(Typeface.DEFAULT_BOLD);
        center.setPadding(60, 60, 60, 60);
        root.addView(center, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        info = new TextView(this);
        info.setTextColor(Color.WHITE);
        info.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        info.setPadding(28, 14, 28, 14);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xAA000000);
        bg.setCornerRadius(24);
        info.setBackground(bg);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.START);
        ip.setMargins(40, 40, 40, 40);
        root.addView(info, ip);

        setContentView(root);

        video.setOnPreparedListener(this::onPrepared);
        video.setOnCompletionListener(mp -> playNext());
        video.setOnErrorListener((mp, what, extra) -> { onPlayError(); return true; });

        LoopService.start(this);
        applySettings();
        showInfo(20_000);
        reloadPlaylist();
        h.postDelayed(health, 30_000);
        h.post(tick);
        h.postDelayed(this::askPermissions, 3000);
    }

    /** Asks (once per launch) for what the player needs to come back to the screen by itself. */
    private void askPermissions() {
        if (isFinishing()) return;
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            try { requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1); } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 23) {
            try {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                if (!pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    android.content.Intent i = new android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                }
            } catch (Throwable ignored) {}
        }
        if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this) && store.watchdog()) {
            try {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("חזרה אוטומטית למסך")
                        .setMessage("כדי שהנגן יחזור לבד למסך אם יוצאים ממנו, צריך לאשר את ההרשאה \"הצגה מעל אפליקציות אחרות\" עבור ComPhone לופ.")
                        .setPositiveButton("לאישור", (d, w) -> {
                            try {
                                startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        android.net.Uri.parse("package:" + getPackageName())));
                            } catch (Throwable e) {
                                startActivity(new android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                            }
                        })
                        .setNegativeButton("לא עכשיו", null)
                        .show();
            } catch (Throwable ignored) {}
        }
    }

    /** Samples playback position so the panel / followers can read it from other threads. */
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            try {
                boolean p = video.isPlaying();
                Player.posMs = p || prepared ? video.getCurrentPosition() : 0;
                Player.posAt = SystemClock.elapsedRealtime();
                Player.playing = p;
                Player.durMs = prepared ? video.getDuration() : 0;
            } catch (Throwable ignored) {}
            h.postDelayed(this, 100);
        }
    };

    // ------------------------------------------------------------------ follower sync

    private boolean prepared = false;
    private String followName;
    private long followPos, followRef;
    private long lastSeek = 0;
    private float speed = 1f;

    private long followTarget() {
        return followPos + (SystemClock.elapsedRealtime() - followRef);
    }

    private double diffAvg = 0;
    private boolean seekCheck = false;
    private long seekAt = 0;
    private boolean haveAvg = false;

    private boolean canSpeed() { return Build.VERSION.SDK_INT >= 23; }

    /** Learned delay between seekTo() and the picture actually being there. */
    private long seekLead() { return getSharedPreferences("sync", MODE_PRIVATE).getLong("lead", 150); }
    private void setSeekLead(long v) { getSharedPreferences("sync", MODE_PRIVATE).edit().putLong("lead", v).apply(); }

    /** Called ~3x/sec on follower devices with the main device's playback position. */
    public void follow(String name, long pos, long localRef, boolean masterPlaying) {
        if (!store.isFollower()) return;
        File f = store.file(name);
        if (f == null || !f.exists()) return; // not downloaded yet: keep playing on our own
        followName = name;
        followPos = pos;
        followRef = localRef;
        if (!name.equals(Player.current)) {
            center.setVisibility(View.GONE);
            haveAvg = false;
            seekCheck = false;
            playByName(name);
            return;
        }
        if (!prepared || !video.isPlaying()) return;
        long now = SystemClock.elapsedRealtime();
        long dur = video.getDuration();
        long target = followTarget();
        long diff = video.getCurrentPosition() - target;
        if (dur > 0) {
            while (diff > dur / 2) diff -= dur;
            while (diff < -dur / 2) diff += dur;
            target = ((target % dur) + dur) % dur;
        }

        // Right after a seek: measure where we landed and learn the seek delay.
        if (seekCheck) {
            if (now - seekAt < 900) return;
            seekCheck = false;
            long lead = seekLead() - (long) (diff * 0.7);
            setSeekLead(Math.max(0, Math.min(1500, lead)));
            haveAvg = false;
        }

        diffAvg = haveAvg ? diffAvg * 0.6 + diff * 0.4 : diff;
        haveAvg = true;
        double d = diffAvg;

        long seekThreshold = canSpeed() ? 700 : 70;
        if (Math.abs(d) > seekThreshold && now - lastSeek > 1500) {
            lastSeek = now;
            seekAt = now;
            seekCheck = true;
            setSpeed(1f);
            long to = target + seekLead();
            if (dur > 0) to = Math.min(Math.max(0, to), dur - 50);
            video.seekTo((int) to);
            return;
        }
        if (canSpeed()) {
            if (Math.abs(d) < 12) setSpeed(1f);
            else setSpeed((float) Math.max(0.9, Math.min(1.1, 1.0 - d / 1500.0)));
        }
    }

    public void stopFollowing() {
        followName = null;
        seekCheck = false;
        haveAvg = false;
        setSpeed(1f);
    }

    private void setSpeed(float s) {
        if (Build.VERSION.SDK_INT < 23 || Math.abs(s - speed) < 0.004f) return;
        MediaPlayer mp = video.player();
        if (mp == null) return;
        try {
            mp.setPlaybackParams(mp.getPlaybackParams().setSpeed(s));
            speed = s;
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent i) {
        super.onNewIntent(i);
        if (pendingName != null) { String n = pendingName; pendingName = null; playByName(n); }
    }

    @Override
    protected void onStart() { super.onStart(); visible = true; }

    @Override
    protected void onResume() {
        super.onResume();
        instance = this;
        visible = true;
        hideSystemUi();
        boolean resumeAfterStop = wasStopped;
        wasStopped = false;
        if (resumeAfterStop && !video.isPlaying() && !list.isEmpty()) {
            if (idx < 0 || idx >= list.size()) idx = 0;
            playIndex(idx);
        }
    }

    @Override
    protected void onStop() { super.onStop(); visible = false; wasStopped = true; }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        if (instance == this) instance = null;
        visible = false;
        Player.current = null;
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) hideSystemUi();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    // ------------------------------------------------------------------ playlist

    public void reloadPlaylist() {
        List<String> nl = store.playlist();
        String cur = Player.current;
        list = nl;
        if (pendingName != null) { String n = pendingName; pendingName = null; playByName(n); return; }
        if (list.isEmpty()) {
            video.stopPlayback();
            Player.current = null;
            idx = -1;
            center.setText(store.isFollower()
                    ? "מסך משני\nמעתיק סרטונים מהמסך הראשי " + store.master() + "…"
                    : "אין סרטונים להצגה\n\nכנסו מהטלפון לכתובת:\n" + Store.panelUrl()
                      + "\n\nאו חברו את המסך לאותה רשת של מסך ראשי – הוא יתחבר אליו לבד");
            center.setVisibility(View.VISIBLE);
            return;
        }
        center.setVisibility(View.GONE);
        int keep = cur == null ? -1 : list.indexOf(cur);
        if (keep >= 0 && video.isPlaying()) {
            idx = keep;
            video.setLooping(list.size() == 1);
        } else {
            playIndex(keep >= 0 ? keep : 0);
        }
    }

    public void playByName(String name) {
        list = store.playlist();
        int i = list.indexOf(name);
        if (i < 0) {
            List<String> all = store.all();
            if (!all.contains(name)) return;
            store.setEnabled(name, true);
            list = store.playlist();
            i = list.indexOf(name);
        }
        center.setVisibility(View.GONE);
        playIndex(i);
    }

    public void playNext() {
        if (list.isEmpty()) { reloadPlaylist(); return; }
        playIndex((idx + 1) % list.size());
    }

    private void playIndex(int i) {
        if (list.isEmpty()) { reloadPlaylist(); return; }
        idx = ((i % list.size()) + list.size()) % list.size();
        String name = list.get(idx);
        File f = store.file(name);
        if (f == null || !f.exists()) { list = store.playlist(); h.postDelayed(this::playNext, 300); return; }
        Player.current = name;
        prepared = false;
        lastPos = -1;
        stuckTicks = 0;
        video.stopPlayback();
        video.setVideoPath(f.getAbsolutePath());
        video.start();
    }

    private void onPrepared(MediaPlayer mp) {
        fails = 0;
        prepared = true;
        speed = 1f;
        video.setLooping(list.size() == 1);
        mp.setLooping(list.size() == 1);
        float v = store.muted() ? 0f : 1f;
        mp.setVolume(v, v);
        video.setVideoSize(mp.getVideoWidth(), mp.getVideoHeight());
        if (store.isFollower() && Player.current != null && Player.current.equals(followName)
                && SyncClient.masterOnline()) {
            long t = followTarget() + seekLead();
            int dur = mp.getDuration();
            if (dur > 0) t = t % dur;
            if (t > 200) {
                mp.seekTo((int) t);
                lastSeek = seekAt = SystemClock.elapsedRealtime();
                seekCheck = true;
                haveAvg = false;
            }
        }
        video.start();
    }

    private void onPlayError() {
        fails++;
        if (fails >= Math.max(1, list.size())) {
            center.setText("לא ניתן לנגן את הסרטונים\nנסה להעלות קובץ MP4 (H.264)\n\n" + Store.panelUrl());
            center.setVisibility(View.VISIBLE);
            fails = 0;
            h.postDelayed(() -> { center.setVisibility(View.GONE); playNext(); }, 15_000);
        } else {
            h.postDelayed(this::playNext, 500);
        }
    }

    public void applySettings() {
        video.setFill("fill".equals(store.fit()));
        MediaPlayer mp = video.player();
        if (mp != null) {
            float v = store.muted() ? 0f : 1f;
            try { mp.setVolume(v, v); } catch (Throwable ignored) {}
        }
    }

    /** Restarts playback if the picture is frozen; re-asserts keep-awake. */
    private final Runnable health = new Runnable() {
        @Override public void run() {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (!list.isEmpty() && visible) {
                int pos = -1;
                try { pos = video.getCurrentPosition(); } catch (Throwable ignored) {}
                if (!video.isPlaying() || pos == lastPos) stuckTicks++; else stuckTicks = 0;
                lastPos = pos;
                if (stuckTicks >= 2) { stuckTicks = 0; playIndex(Math.max(idx, 0)); }
            }
            h.postDelayed(this, 30_000);
        }
    };

    private void showInfo(long ms) {
        info.setText("ComPhone לופ  ·  פנל ניהול: " + Store.panelUrl());
        info.setVisibility(View.VISIBLE);
        h.removeCallbacks(hideInfo);
        h.postDelayed(hideInfo, ms);
    }

    private final Runnable hideInfo = () -> info.setVisibility(View.GONE);

    // ------------------------------------------------------------------ remote keys

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        switch (code) {
            case KeyEvent.KEYCODE_BACK: {
                long now = SystemClock.elapsedRealtime();
                backCount = now - lastBack < 2500 ? backCount + 1 : 1;
                lastBack = now;
                if (backCount >= 3) {
                    LoopService.pauseWatchdog(10 * 60_000L);
                    Toast.makeText(this, "יציאה ל-10 דקות. אחר כך הנגן יחזור לבד", Toast.LENGTH_LONG).show();
                    finish();
                } else {
                    Toast.makeText(this, "לחץ חזור עוד " + (3 - backCount) + " פעמים ליציאה", Toast.LENGTH_SHORT).show();
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                playNext();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (!list.isEmpty()) playIndex(idx - 1);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_MENU:
                showInfo(10_000);
                return true;
        }
        return super.onKeyDown(code, e);
    }

    // ------------------------------------------------------------------ video view with fit / fill

    public static final class FillVideoView extends VideoView {
        private boolean fill;
        private int vw, vh;
        private MediaPlayer mp;

        public FillVideoView(Context c) {
            super(c);
            super.setOnPreparedListener(m -> { mp = m; if (ext != null) ext.onPrepared(m); });
        }

        private MediaPlayer.OnPreparedListener ext;

        @Override public void setOnPreparedListener(MediaPlayer.OnPreparedListener l) { ext = l; }

        MediaPlayer player() { return mp; }

        void setLooping(boolean l) {
            try { if (mp != null) mp.setLooping(l); } catch (Throwable ignored) {}
        }

        @Override public void stopPlayback() { mp = null; super.stopPlayback(); }

        void setVideoSize(int w, int h) { vw = w; vh = h; requestLayout(); }

        void setFill(boolean f) { fill = f; requestLayout(); }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = getDefaultSize(0, wSpec), h = getDefaultSize(0, hSpec);
            if (fill || vw <= 0 || vh <= 0) { setMeasuredDimension(w, h); return; }
            if ((long) vw * h > (long) w * vh) h = (int) ((long) w * vh / vw);
            else w = (int) ((long) h * vw / vh);
            setMeasuredDimension(w, h);
        }
    }
}
