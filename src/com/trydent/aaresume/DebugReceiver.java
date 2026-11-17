package com.trydent.aaresume;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * adb test hook: pretend Android Auto just connected.
 *   adb shell am broadcast -a com.trydent.aaresume.SIMULATE -n com.trydent.aaresume/.DebugReceiver
 * Pass --ez any_device false to keep the Bluetooth device-name check (on by default it is skipped).
 */
public class DebugReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        ResumeService svc = ResumeService.instance;
        if (svc == null) {
            EventLog.add(context, "simulate: service not running (is notification access granted?)");
            return;
        }
        svc.simulateProjectionStart(intent.getBooleanExtra("any_device", true));
    }
}
