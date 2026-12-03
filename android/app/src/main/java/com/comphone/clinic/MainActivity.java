package com.comphone.clinic;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(ClinicNativePlugin.class);
        super.onCreate(savedInstanceState);
    }
}
