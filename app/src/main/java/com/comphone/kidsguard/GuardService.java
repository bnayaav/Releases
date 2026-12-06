package com.comphone.kidsguard;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import java.util.HashSet;
import java.util.Set;

public class GuardService extends AccessibilityService {

    static final String TARGET = "de.ozerov.fully";
    private static final long CHECK_INTERVAL_MS = 1500;
    private static final long EVENT_DELAY_MS = 250;
    private static final long MIN_GAP_MS = 700;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> allowed = new HashSet<>();
    private long lastAction = 0;

    private final Runnable periodic = new Runnable() {
        @Override
        public void run() {
            check(null);
            handler.postDelayed(this, CHECK_INTERVAL_MS);
        }
    };

    private final Runnable delayedCheck = () -> check(null);

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        buildAllowed();
        handler.removeCallbacks(periodic);
        handler.post(periodic);
    }

    private void buildAllowed() {
        allowed.clear();
        allowed.add(TARGET);
        allowed.add(getPackageName());
        allowed.add("com.google.android.permissioncontroller");
        allowed.add("com.android.permissioncontroller");
        allowed.add("com.google.android.packageinstaller");
        allowed.add("com.android.packageinstaller");
        try {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
                    allowed.add(info.getPackageName());
                }
            }
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOWS_CHANGED) return;
        handler.removeCallbacks(delayedCheck);
        handler.postDelayed(delayedCheck, EVENT_DELAY_MS);
    }

    private String activePackage() {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return null;
            CharSequence pkg = root.getPackageName();
            return pkg == null ? null : pkg.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isLocked() {
        KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
        return km != null && km.isKeyguardLocked();
    }

    private void check(String ignored) {
        if (isLocked()) return;
        String pkg = activePackage();
        if (pkg == null || allowed.contains(pkg)) return;

        long now = SystemClock.elapsedRealtime();
        if (now - lastAction < MIN_GAP_MS) return;
        lastAction = now;

        if ("com.android.systemui".equals(pkg)) {
            if (Build.VERSION.SDK_INT >= 31) {
                performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK);
            }
            handler.postDelayed(this::bringBack, 300);
            return;
        }
        bringBack();
    }

    private void bringBack() {
        Intent launch = getPackageManager().getLaunchIntentForPackage(TARGET);
        if (launch == null) return;
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        try {
            startActivity(launch);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
