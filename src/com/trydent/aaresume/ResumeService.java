package com.trydent.aaresume;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.util.Log;
import android.view.KeyEvent;

import java.util.List;
import java.util.Locale;

/**
 * Resumes media that Android Auto interrupts when it connects.
 *
 * On a warm car start the stock Bluetooth reconnects first and the car sends PLAY, so music
 * starts in the car; a few seconds later wireless Android Auto connects and pauses it. When
 * Android Auto connects and media was playing just before, this waits for the pause and sends
 * PLAY once (the same media-button route the car's own PLAY takes), but only while a chosen
 * Bluetooth audio device is the output, so it never resumes on the phone speaker.
 *
 * It is a NotificationListenerService only so the system keeps it running; it ignores
 * notifications.
 */
public class ResumeService extends NotificationListenerService {
    static final String PREFS = "settings";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_DEVICES = "devices";
    static final String DEFAULT_DEVICES = "RS5";

    static final Uri CAR_URI = Uri.parse("content://androidx.car.app.connection");
    static final String CAR_COLUMN = "CarConnectionState";
    static final String CAR_ACTION = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";

    /** Media must have been playing within this long before Android Auto connects. */
    static final long ARM_LOOKBACK_MS = 10_000;
    /** How long after Android Auto connects to keep watching for the interruption. */
    static final long WINDOW_MS = 15_000;
    /** Media must be stopped this long before PLAY is sent (skips gaps between tracks). */
    static final long STOPPED_FOR_MS = 1_500;
    /** Wait between a PLAY and a retry. */
    static final long RETRY_GAP_MS = 4_000;
    static final int MAX_RESUMES = 2;
    static final long TICK_MS = 500;
    /** After a Bluetooth audio device connects, poll Android Auto's state this long. */
    static final long POLL_FOR_MS = 120_000;
    static final long POLL_MS = 1_000;

    static volatile ResumeService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioManager audio;
    private boolean started;

    /** -1 until first read; 0 = not connected, 1 = native, 2 = projection (Android Auto). */
    private int carState = -1;
    private boolean playing;
    private long lastPlayingAt;   // elapsedRealtime; last moment media was seen playing
    private long stoppedSince;    // elapsedRealtime; when media last stopped
    private long pollUntil;

    private boolean watching;
    private long windowEnd;
    private long nextPlayAllowedAt;
    private int resumes;
    private boolean anyDevice;
    private boolean waitingLogged;

    // ---- lifecycle -------------------------------------------------------------------------

    @Override
    public void onListenerConnected() {
        start();
    }

    @Override
    public void onListenerDisconnected() {
        stop();
        requestRebind(new ComponentName(this, ResumeService.class));
    }

    @Override
    public void onDestroy() {
        stop();
        super.onDestroy();
    }

    private void start() {
        if (started) return;
        started = true;
        instance = this;
        audio = getSystemService(AudioManager.class);

        audio.registerAudioPlaybackCallback(playbackCallback, handler);
        updatePlaying(audio.getActivePlaybackConfigurations());
        registerReceiver(carReceiver, new IntentFilter(CAR_ACTION), Context.RECEIVER_EXPORTED);
        try {
            getContentResolver().registerContentObserver(CAR_URI, false, carObserver);
        } catch (RuntimeException e) {
            Log.w(EventLog.TAG, "car state observer unavailable", e);
        }
        audio.registerAudioDeviceCallback(deviceCallback, handler);
        refreshCarState("start");
        EventLog.add(this, "service started; Android Auto state " + carState
                + ", media " + (playing ? "playing" : "stopped"));
    }

    private void stop() {
        if (!started) return;
        started = false;
        if (instance == this) instance = null;
        handler.removeCallbacksAndMessages(null);
        audio.unregisterAudioPlaybackCallback(playbackCallback);
        audio.unregisterAudioDeviceCallback(deviceCallback);
        try {
            unregisterReceiver(carReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        getContentResolver().unregisterContentObserver(carObserver);
        EventLog.add(this, "service stopped");
    }

    // ---- media playback tracking -----------------------------------------------------------

    private final AudioManager.AudioPlaybackCallback playbackCallback =
            new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    updatePlaying(configs);
                }
            };

    /** The callback only lists players that are currently started. */
    private static boolean mediaIn(List<AudioPlaybackConfiguration> configs) {
        for (AudioPlaybackConfiguration c : configs) {
            if (c.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA) return true;
        }
        return false;
    }

    private void updatePlaying(List<AudioPlaybackConfiguration> configs) {
        boolean now = mediaIn(configs);
        long t = SystemClock.elapsedRealtime();
        if (now || playing) lastPlayingAt = t;
        if (now == playing) return;
        playing = now;
        if (!now) stoppedSince = t;
        Log.d(EventLog.TAG, "media " + (now ? "playing" : "stopped"));
        if (watching) EventLog.add(this, "  media " + (now ? "playing" : "stopped"));
    }

    // ---- Android Auto connection state -----------------------------------------------------

    private final BroadcastReceiver carReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshCarState("broadcast");
        }
    };

    private final ContentObserver carObserver = new ContentObserver(handler) {
        @Override
        public void onChange(boolean selfChange) {
            refreshCarState("observer");
        }
    };

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            for (AudioDeviceInfo d : added) {
                if (d.isSink() && d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    Log.i(EventLog.TAG, "A2DP output added: " + d.getProductName());
                    // The car's Bluetooth often comes up first on a warm start; watch for Android
                    // Auto closely for a while in case its broadcast is late or missed.
                    pollUntil = SystemClock.elapsedRealtime() + POLL_FOR_MS;
                    handler.removeCallbacks(poll);
                    handler.post(poll);
                }
            }
        }
    };

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refreshCarState("poll");
            if (carState == 0 && SystemClock.elapsedRealtime() < pollUntil) {
                handler.postDelayed(this, POLL_MS);
            }
        }
    };

    private int queryCarState() {
        try (Cursor c = getContentResolver().query(
                CAR_URI, new String[] {CAR_COLUMN}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getInt(c.getColumnIndexOrThrow(CAR_COLUMN));
        } catch (RuntimeException e) {
            Log.w(EventLog.TAG, "car state query failed", e);
        }
        return 0;
    }

    private void refreshCarState(String why) {
        int s = queryCarState();
        if (s == carState) return;
        int old = carState;
        carState = s;
        if (old == -1) return; // first read at startup; not a transition
        EventLog.add(this, "Android Auto state " + old + " -> " + s + " (" + why + ")");
        if (old == 0 && s != 0) onProjectionStarted(false);
        if (s == 0 && watching) endWatch("Android Auto disconnected");
    }

    int carState() {
        return carState;
    }

    // ---- resume logic ----------------------------------------------------------------------

    void simulateProjectionStart(boolean anyDevice) {
        handler.post(() -> {
            EventLog.add(this, "simulated Android Auto connect" + (anyDevice ? " (any output)" : ""));
            onProjectionStarted(anyDevice);
        });
    }

    private void onProjectionStarted(boolean anyDevice) {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!p.getBoolean(KEY_ENABLED, true)) {
            EventLog.add(this, "disabled; ignoring");
            return;
        }
        long t = SystemClock.elapsedRealtime();
        boolean recent = lastPlayingAt > 0 && t - lastPlayingAt <= ARM_LOOKBACK_MS;
        if (!playing && !recent) {
            EventLog.add(this, "no media in the last " + ARM_LOOKBACK_MS / 1000 + "s; nothing to do");
            return;
        }
        EventLog.add(this, "media " + (playing ? "is playing" : "stopped "
                + (t - stoppedSince) / 100 / 10.0 + "s ago") + "; watching "
                + WINDOW_MS / 1000 + "s for an interruption");
        watching = true;
        windowEnd = t + WINDOW_MS;
        nextPlayAllowedAt = 0;
        resumes = 0;
        waitingLogged = false;
        this.anyDevice = anyDevice;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long t = SystemClock.elapsedRealtime();
            if (t > windowEnd) {
                endWatch("window ended");
                return;
            }
            updatePlaying(audio.getActivePlaybackConfigurations());
            if (!playing && t - stoppedSince >= STOPPED_FOR_MS && t >= nextPlayAllowedAt) {
                String dev = targetDevice();
                if (dev == null && !anyDevice) {
                    if (!waitingLogged) {
                        waitingLogged = true;
                        EventLog.add(ResumeService.this,
                                "  stopped, but the media output isn't a listed Bluetooth device; not resuming");
                    }
                } else {
                    sendPlay();
                    resumes++;
                    nextPlayAllowedAt = t + RETRY_GAP_MS;
                    EventLog.add(ResumeService.this, "sent PLAY (" + resumes + "/" + MAX_RESUMES
                            + ") output " + (dev != null ? dev : "any"));
                    if (resumes >= MAX_RESUMES) {
                        // Leave a little time to log whether the last one took.
                        windowEnd = Math.min(windowEnd, t + RETRY_GAP_MS);
                        nextPlayAllowedAt = Long.MAX_VALUE;
                    }
                }
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    private void endWatch(String why) {
        if (!watching) return;
        watching = false;
        handler.removeCallbacks(tick);
        EventLog.add(this, "done (" + why + "): " + resumes + " PLAY sent, media "
                + (playing ? "playing" : "stopped"));
    }

    /** Name of the current Bluetooth media output if it matches the configured names. */
    private String targetDevice() {
        String cfg = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_DEVICES, DEFAULT_DEVICES);
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            String name = String.valueOf(d.getProductName());
            if (matches(name, cfg)) return name;
        }
        return null;
    }

    static boolean matches(String name, String cfg) {
        String n = name.trim().toLowerCase(Locale.ROOT);
        boolean any = true;
        for (String part : cfg.split(",")) {
            String want = part.trim().toLowerCase(Locale.ROOT);
            if (want.isEmpty()) continue;
            any = false;
            if (n.equals(want)) return true;
        }
        return any; // empty list = any Bluetooth media device
    }

    private void sendPlay() {
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
        audio.dispatchMediaKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
    }
}
