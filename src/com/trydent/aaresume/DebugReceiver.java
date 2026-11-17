package com.trydent.aaresume;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * adb test hook: pretend the car's Bluetooth or Android Auto just connected.
 *   adb shell am broadcast -a com.trydent.aaresume.SIMULATE -n com.trydent.aaresume/.DebugReceiver \
 *       --es event bluetooth        (or: --es event aa, the default)
 * The Bluetooth device-name check is skipped unless you pass --ez any_device false.
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        ResumeService svc = ResumeService.instance;
        if (svc == null) {
            EventLog.add(context, "simulate: service not running (is notification access granted?)");
            return;
        }
        String event = intent.getStringExtra("event");
        svc.simulate("bluetooth".equals(event) ? "bluetooth" : "aa",
                intent.getBooleanExtra("any_device", true));
    }
}
