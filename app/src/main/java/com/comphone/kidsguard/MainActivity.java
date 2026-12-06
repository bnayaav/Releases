package com.comphone.kidsguard;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {

    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(48, 48, 48, 48);
        root.setBackgroundColor(Color.WHITE);

        status = new TextView(this);
        status.setTextSize(22);
        status.setGravity(Gravity.CENTER);
        status.setTextColor(Color.BLACK);
        root.addView(status);

        Button open = new Button(this);
        open.setText("פתח הגדרות נגישות");
        open.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(open);

        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        status.setText(isEnabled()
                ? "השומר פעיל – Fully יחזור למסך בכל יציאה"
                : "השומר כבוי – יש להפעיל אותו בהגדרות הנגישות");
    }

    private boolean isEnabled() {
        String list = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(list)) return false;
        String me = getPackageName() + "/" + GuardService.class.getName();
        String shortMe = getPackageName() + "/.GuardService";
        for (String s : list.split(":")) {
            if (s.equalsIgnoreCase(me) || s.equalsIgnoreCase(shortMe)) return true;
        }
        return false;
    }
}
