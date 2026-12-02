package com.trydent.aaresume;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {
    private TextView status;
    private TextView log;
    private Button access;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        SharedPreferences p = getSharedPreferences(ResumeService.PREFS, MODE_PRIVATE);
        int pad = dp(16);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(pad, pad, pad, pad);

        TextView about = new TextView(this);
        about.setText("When the car's Bluetooth connects, this starts the app below and keeps it "
                + "playing while Android Auto connects. It only presses play while one of the "
                + "Bluetooth devices below is the media output, so it never plays on the phone. "
                + "If one of the recent apps below played more recently, within the time limit, "
                + "it resumes that app instead.");
        about.setPadding(0, 0, 0, dp(12));
        col.addView(about);

        status = new TextView(this);
        col.addView(status);

        access = new Button(this);
        access.setText("Open notification access");
        access.setOnClickListener(v -> startActivity(
                new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        col.addView(access);

        Switch startOn = new Switch(this);
        startOn.setText("Start music when the car's Bluetooth connects");
        startOn.setChecked(p.getBoolean(ResumeService.KEY_START_ON_CONNECT, true));
        startOn.setOnCheckedChangeListener((b, on) ->
                p.edit().putBoolean(ResumeService.KEY_START_ON_CONNECT, on).apply());
        startOn.setPadding(0, dp(12), 0, dp(4));
        col.addView(startOn);

        Switch enabled = new Switch(this);
        enabled.setText("Resume whatever was playing if Android Auto reconnects mid-drive");
        enabled.setChecked(p.getBoolean(ResumeService.KEY_ENABLED, true));
        enabled.setOnCheckedChangeListener((b, on) ->
                p.edit().putBoolean(ResumeService.KEY_ENABLED, on).apply());
        enabled.setPadding(0, dp(4), 0, dp(12));
        col.addView(enabled);

        TextView playerLabel = new TextView(this);
        playerLabel.setText("App to start (package name)");
        col.addView(playerLabel);

        EditText playerPkg = new EditText(this);
        playerPkg.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        playerPkg.setSingleLine(true);
        playerPkg.setText(p.getString(ResumeService.KEY_PLAYER, ResumeService.DEFAULT_PLAYER));
        col.addView(playerPkg);

        TextView recentLabel = new TextView(this);
        recentLabel.setText("Resume one of these instead if it played more recently "
                + "(package names, comma separated)");
        recentLabel.setPadding(0, dp(8), 0, 0);
        col.addView(recentLabel);

        EditText recentApps = new EditText(this);
        recentApps.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        recentApps.setText(p.getString(ResumeService.KEY_RECENT_APPS,
                ResumeService.DEFAULT_RECENT_APPS));
        col.addView(recentApps);

        TextView minutesLabel = new TextView(this);
        minutesLabel.setText("...if it played within this many minutes");
        col.addView(minutesLabel);

        EditText minutes = new EditText(this);
        minutes.setInputType(InputType.TYPE_CLASS_NUMBER);
        minutes.setSingleLine(true);
        minutes.setText(String.valueOf(p.getInt(ResumeService.KEY_RECENT_MINUTES,
                ResumeService.DEFAULT_RECENT_MINUTES)));
        col.addView(minutes);

        TextView devLabel = new TextView(this);
        devLabel.setText("Bluetooth media devices (comma separated, blank = any)");
        devLabel.setPadding(0, dp(8), 0, 0);
        col.addView(devLabel);

        EditText devices = new EditText(this);
        devices.setInputType(InputType.TYPE_CLASS_TEXT);
        devices.setSingleLine(true);
        devices.setText(p.getString(ResumeService.KEY_DEVICES, ResumeService.DEFAULT_DEVICES));
        col.addView(devices);

        TextView boxLabel = new TextView(this);
        boxLabel.setText("Android Auto boxes that play music through Android Auto "
                + "(Bluetooth names, comma separated)");
        boxLabel.setPadding(0, dp(8), 0, 0);
        col.addView(boxLabel);

        EditText boxes = new EditText(this);
        boxes.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        boxes.setSingleLine(true);
        boxes.setText(p.getString(ResumeService.KEY_BOXES, ResumeService.DEFAULT_BOXES));
        col.addView(boxes);

        Button save = new Button(this);
        save.setText("Save");
        save.setOnClickListener(v -> {
            int mins;
            try {
                mins = Math.max(0, Integer.parseInt(minutes.getText().toString().trim()));
            } catch (NumberFormatException e) {
                mins = ResumeService.DEFAULT_RECENT_MINUTES;
            }
            minutes.setText(String.valueOf(mins));
            p.edit().putString(ResumeService.KEY_DEVICES, devices.getText().toString().trim())
                    .putString(ResumeService.KEY_RECENT_APPS, recentApps.getText().toString().trim())
                    .putInt(ResumeService.KEY_RECENT_MINUTES, mins)
                    .putString(ResumeService.KEY_PLAYER, playerPkg.getText().toString().trim())
                    .putString(ResumeService.KEY_BOXES, boxes.getText().toString().trim())
                    .apply();
            devices.clearFocus();
            boxes.clearFocus();
            playerPkg.clearFocus();
            recentApps.clearFocus();
            minutes.clearFocus();
            refresh();
        });
        col.addView(save);

        LinearLayout row = new LinearLayout(this);
        TextView logTitle = new TextView(this);
        logTitle.setText("Recent events");
        logTitle.setTextSize(18);
        logTitle.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(logTitle);
        Button reload = new Button(this);
        reload.setText("Refresh");
        reload.setOnClickListener(v -> refresh());
        row.addView(reload);
        Button clear = new Button(this);
        clear.setText("Clear");
        clear.setOnClickListener(v -> {
            EventLog.clear(this);
            refresh();
        });
        row.addView(clear);
        row.setPadding(0, dp(16), 0, 0);
        col.addView(row);

        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(12);
        log.setTextIsSelectable(true);
        col.addView(log);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(col);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets i = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean granted = getSystemService(NotificationManager.class)
                .isNotificationListenerAccessGranted(new ComponentName(this, ResumeService.class));
        ResumeService svc = ResumeService.instance;
        String aa = svc == null ? "unknown" : switch (svc.carState()) {
            case 0 -> "not connected";
            case 1 -> "native";
            case 2 -> "connected";
            default -> "unknown";
        };
        status.setText("Notification access: " + (granted ? "granted" : "NOT granted (required)")
                + "\nService: " + (svc != null ? "running" : "not running")
                + "\nAndroid Auto: " + aa);
        access.setVisibility(granted ? View.GONE : View.VISIBLE);

        List<String> lines = EventLog.read(this);
        Collections.reverse(lines);
        log.setText(lines.isEmpty() ? "(none yet)" : String.join("\n", lines));
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
