package com.comphone.tvloop;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;

/** Starts the panel service and the player automatically after power-on or an app update. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Context app = c.getApplicationContext();
        LoopService.start(app);
        PendingResult pr = goAsync();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            Player.launch(app);
            pr.finish();
        }, 4000);
    }
}
