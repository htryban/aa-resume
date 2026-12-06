package com.trydent.aaresume;

import android.app.Notification;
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
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Starts a chosen media app (Spotify) when the car's Bluetooth connects, and keeps it playing
 * through Android Auto's connection, which otherwise pauses it. If one of the "recent" apps
 * (YouTube, Patreon, ...) played more recently than that, within {@link #KEY_RECENT_MINUTES},
 * it resumes that app instead.
 *
 * <ul>
 *   <li>Car Bluetooth (a listed A2DP device) connects: for {@link #CONNECT_WINDOW_MS} make sure
 *       the app is playing, pressing play on it when it isn't.</li>
 *   <li>Android Auto connects within {@link #AA_AFTER_CONNECT_MS} of that: keep watching until
 *       {@link #WINDOW_MS} after Android Auto connected, since its session start pauses media.</li>
 *   <li>Android Auto (re)connects later in a drive: if any media was playing just before, resume
 *       whatever it was with a normal media-button PLAY.</li>
 * </ul>
 * Nothing is ever played unless a listed Bluetooth device is the media output, so it can't
 * start in a pocket.
 *
 * <p>It is a NotificationListenerService so the system keeps it running and so it may see media
 * sessions; it ignores notifications.
 */
public class ResumeService extends NotificationListenerService {
    static final String PREFS = "settings";
    static final String KEY_START_ON_CONNECT = "start_on_connect";
    static final String KEY_PLAYER = "player";
    static final String DEFAULT_PLAYER = "com.spotify.music";
    static final String KEY_ENABLED = "enabled"; // resume after a mid-drive Android Auto connect
    static final String KEY_DEVICES = "devices";
    static final String DEFAULT_DEVICES = "RS5";
    /**
     * Android Auto boxes that carry music themselves. Their Bluetooth audio connects first, then
     * the phone drops it on purpose once Android Auto is up and sends media through Android Auto
     * (remote submix) instead. While Android Auto is connected and the box is still connected
     * (its Bluetooth audio, or its call link once audio has dropped), playing is safe.
     */
    static final String KEY_BOXES = "aa_boxes";
    static final String DEFAULT_BOXES = "XDCPA73W";
    /**
     * Apps to resume instead of the player when they played within the last
     * {@link #KEY_RECENT_MINUTES} minutes, and more recently than the player.
     */
    static final String KEY_RECENT_APPS = "recent_apps";
    static final String DEFAULT_RECENT_APPS =
            "app.morphe.android.youtube, com.patreon.android, com.fourthwall.wla.benemil";
    static final String KEY_RECENT_MINUTES = "recent_minutes";
    static final int DEFAULT_RECENT_MINUTES = 15;
    /** Wall-clock time each package's media session last played, keyed by package. */
    static final String LAST_PLAYED_PREFS = "last_played";
    /** When a listed Bluetooth audio device drops mid-watch, keep watching this much longer. */
    static final long HANDOVER_MS = 20_000;

    static final Uri CAR_URI = Uri.parse("content://androidx.car.app.connection");
    static final String CAR_COLUMN = "CarConnectionState";
    static final String CAR_ACTION = "androidx.car.app.connection.action.CAR_CONNECTION_UPDATED";

    /** After the car's Bluetooth connects, keep the player playing this long. */
    static final long CONNECT_WINDOW_MS = 25_000;
    /** An Android Auto connect this soon after the car's Bluetooth counts as part of the start. */
    static final long AA_AFTER_CONNECT_MS = 120_000;
    /** After Android Auto connects, keep watching this long for the interruption. */
    static final long WINDOW_MS = 15_000;
    /** Mid-drive Android Auto connect: media must have played within this long before. */
    static final long ARM_LOOKBACK_MS = 10_000;
    /** Media must be stopped this long before play is pressed (skips gaps between tracks). */
    static final long STOPPED_FOR_MS = 1_500;
    /**
     * After the car's Bluetooth connects, wait this long before the first press. The Audi opens
     * its AVRCP control channel 0.5–1.1 s after A2DP and immediately sends STOP, which would
     * pause anything started before then.
     */
    static final long FIRST_PRESS_DELAY_MS = 2_500;
    /**
     * When the watched app stops after it was playing, wait this long before pressing play. You
     * may have started something else, which can take a moment to buffer before it plays.
     */
    static final long TAKEOVER_GRACE_MS = 3_000;
    /** Another app playing this long while the watched app is stopped means you chose it. */
    static final long OTHER_FOR_MS = 1_000;
    /** Wait between presses. */
    static final long RETRY_GAP_MS = 4_000;
    static final int MAX_PRESSES = 4;
    static final long TICK_MS = 500;
    /** After the car's Bluetooth connects, poll Android Auto's state this long. */
    static final long POLL_MS = 1_000;

    static volatile ResumeService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private AudioManager audio;
    private PlayerControl player;
    private boolean started;

    /** -1 until first read; 0 = not connected, 1 = native, 2 = projection (Android Auto). */
    private int carState = -1;
    private final Set<Integer> a2dpIds = new HashSet<>();
    private long carBtAt;         // elapsedRealtime the listed car Bluetooth last connected; 0 = not
    private boolean playing;      // any media player started (all users and profiles)
    private long lastPlayingAt;
    private long stoppedSince;
    private long pollUntil;
    /** The app chosen when the car's Bluetooth connected, kept through Android Auto's start. */
    private String startPkg;
    /**
     * You played something else yourself during this car start: no more starting the chosen
     * app; Android Auto's connect then resumes whatever you were playing instead.
     */
    private boolean userChose;

    // Per-session playback tracking, to know when each app last played.
    private MediaSessionManager sessions;
    private ComponentName self;
    private final Map<MediaSession.Token, Tracked> tracked = new HashMap<>();

    // Watch state
    private boolean watching;
    private String watchPkg;      // null = resume whatever was playing; else keep this app playing
    private long windowEnd;
    private long notPlayingSince;
    private long nextPressAt;
    private int presses;
    private boolean anyDevice;    // test hook: skip the Bluetooth-device check
    private boolean waitingLogged;
    private String lastPlayerState;
    private long watchStart;
    private boolean sawPlaying;   // the watched app has played during this watch
    private long otherSince;      // another app has been playing since; 0 = not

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
        self = new ComponentName(this, ResumeService.class);
        player = new PlayerControl(this, handler, self, this::trackedControllers);

        // Devices already connected now are not "new connections".
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) a2dpIds.add(d.getId());
        }
        audio.registerAudioPlaybackCallback(playbackCallback, handler);
        updatePlaying(audio.getActivePlaybackConfigurations());
        registerReceiver(carReceiver, new IntentFilter(CAR_ACTION), Context.RECEIVER_EXPORTED);
        try {
            getContentResolver().registerContentObserver(CAR_URI, false, carObserver);
        } catch (RuntimeException e) {
            Log.w(EventLog.TAG, "car state observer unavailable", e);
        }
        audio.registerAudioDeviceCallback(deviceCallback, handler);
        sessions = getSystemService(MediaSessionManager.class);
        try {
            sessions.addOnActiveSessionsChangedListener(sessionsListener, self, handler);
            trackSessions(sessions.getActiveSessions(self));
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) for (StatusBarNotification sbn : active) onNotificationPosted(sbn);
        } catch (RuntimeException e) {
            Log.w(EventLog.TAG, "media sessions unavailable", e);
        }
        refreshCarState("start");
        EventLog.add(this, "service started; Android Auto state " + carState
                + ", media " + (playing ? "playing" : "stopped"));
        EventLog.add(this, "  sessions: " + describeSessions());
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
        sessions.removeOnActiveSessionsChangedListener(sessionsListener);
        for (Tracked tr : tracked.values()) tr.release();
        tracked.clear();
        player.release();
        a2dpIds.clear();
        EventLog.add(this, "service stopped");
    }

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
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
        if (watching && watchPkg == null) EventLog.add(this, "  media " + (now ? "playing" : "stopped"));
    }

    // ---- per-app "last played" -------------------------------------------------------------

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            list -> trackSessions(list);

    /*
     * Only sessions of apps in this (the main) user count. Copies in a clone or work profile,
     * such as a cloned YouTube, are deliberately left out. Sessions come from getActiveSessions,
     * which lists only this user's, and from this user's media notifications, which also cover a
     * session that has gone inactive. A session is followed until it is destroyed.
     */

    private void trackSessions(List<MediaController> list) {
        if (list != null) for (MediaController c : list) track(c);
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (!started || !sbn.getUser().equals(android.os.Process.myUserHandle())) return;
        MediaSession.Token t = sbn.getNotification().extras.getParcelable(
                Notification.EXTRA_MEDIA_SESSION, MediaSession.Token.class);
        if (t != null && !tracked.containsKey(t)) track(new MediaController(this, t));
    }

    private void track(MediaController c) {
        MediaSession.Token t = c.getSessionToken();
        if (tracked.containsKey(t)) return;
        tracked.put(t, new Tracked(c));
        Log.d(EventLog.TAG, "tracking session of " + c.getPackageName());
    }

    private String describeSessions() {
        StringBuilder sb = new StringBuilder();
        for (Tracked tr : tracked.values()) {
            PlaybackState st = tr.c.getPlaybackState();
            if (sb.length() > 0) sb.append(", ");
            sb.append(tr.c.getPackageName()).append(' ')
                    .append(st == null ? "no state" : PlayerControl.stateName(st.getState()));
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    /** Every session of this user seen so far that still exists. */
    List<MediaController> trackedControllers() {
        List<MediaController> out = new ArrayList<>();
        for (Tracked tr : tracked.values()) out.add(tr.c);
        return out;
    }

    /** One session's playback; records the time whenever it is playing or stops playing. */
    private final class Tracked extends MediaController.Callback {
        final MediaController c;
        boolean playing;
        long playingSince;        // elapsedRealtime this session last started playing

        Tracked(MediaController c) {
            this.c = c;
            update(c.getPlaybackState());
            c.registerCallback(this, handler);
        }

        void update(PlaybackState s) {
            boolean now = s != null && PlayerControl.isPlayingState(s.getState());
            if (now || playing) markPlayed(c.getPackageName());
            if (now && !playing) playingSince = SystemClock.elapsedRealtime();
            playing = now;
        }

        @Override
        public void onPlaybackStateChanged(PlaybackState s) {
            update(s);
        }

        @Override
        public void onSessionDestroyed() {
            update(null);
            c.unregisterCallback(this);
            tracked.remove(c.getSessionToken());
        }

        void release() {
            if (playing) markPlayed(c.getPackageName());
            c.unregisterCallback(this);
        }
    }

    private void markPlayed(String pkg) {
        getSharedPreferences(LAST_PLAYED_PREFS, MODE_PRIVATE).edit()
                .putLong(pkg, System.currentTimeMillis()).apply();
    }

    /** Wall-clock time the app last played (now if it is playing), or 0 if never seen. */
    private long lastPlayed(String pkg) {
        for (Tracked tr : tracked.values()) {
            if (tr.playing && pkg.equals(tr.c.getPackageName())) return System.currentTimeMillis();
        }
        return getSharedPreferences(LAST_PLAYED_PREFS, MODE_PRIVATE).getLong(pkg, 0);
    }

    /**
     * The app to start: the recent app that played last, if it did so within the time limit,
     * more recently than the default player, and still has a media session to resume;
     * otherwise the default player (Spotify).
     */
    private String choosePlayer() {
        SharedPreferences p = prefs();
        String def = p.getString(KEY_PLAYER, DEFAULT_PLAYER).trim();
        long limit = p.getInt(KEY_RECENT_MINUTES, DEFAULT_RECENT_MINUTES) * 60_000L;
        long now = System.currentTimeMillis();
        String best = null;
        long bestAt = 0;
        for (String part : p.getString(KEY_RECENT_APPS, DEFAULT_RECENT_APPS).split(",")) {
            String pkg = part.trim();
            if (pkg.isEmpty() || pkg.equals(def)) continue;
            long at = lastPlayed(pkg);
            if (at <= 0 || now - at > limit) continue;
            if (player.controller(pkg) == null) {
                EventLog.add(this, pkg + " played " + ago(now - at)
                        + " ago but its media session is gone; can't resume it");
                continue;
            }
            if (!player.canResume(pkg)) {
                EventLog.add(this, pkg + " played " + ago(now - at) + " ago but its player has "
                        + "shut down (" + player.describe(pkg) + "); can't resume it");
                continue;
            }
            if (at > bestAt) {
                best = pkg;
                bestAt = at;
            }
        }
        if (best == null) return def;
        long defAt = def.isEmpty() ? 0 : lastPlayed(def);
        if (defAt > bestAt) {
            EventLog.add(this, best + " played " + ago(now - bestAt) + " ago, but " + def
                    + " played after it; starting " + def);
            return def;
        }
        EventLog.add(this, best + " played " + ago(now - bestAt) + " ago; resuming it instead of "
                + (def.isEmpty() ? "nothing" : def));
        return best;
    }

    private static String ago(long ms) {
        long s = ms / 1000;
        return s < 60 ? s + "s" : s / 60 + "m " + s % 60 + "s";
    }

    // ---- car Bluetooth ---------------------------------------------------------------------

    private final AudioDeviceCallback deviceCallback = new AudioDeviceCallback() {
        @Override
        public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
            for (AudioDeviceInfo d : added) {
                if (!d.isSink() || d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
                if (!a2dpIds.add(d.getId())) continue; // already known (e.g. initial callback)
                String name = String.valueOf(d.getProductName());
                boolean box = isBox(name);
                boolean listed = box || matches(name, prefs().getString(KEY_DEVICES, DEFAULT_DEVICES));
                EventLog.add(ResumeService.this, "Bluetooth media connected: " + name
                        + (box ? " (Android Auto box)" : listed ? "" : " (not listed; ignoring)"));
                if (listed) onCarBluetoothConnected(false);
            }
        }

        @Override
        public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
            for (AudioDeviceInfo d : removed) {
                if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
                if (!a2dpIds.remove(d.getId())) continue;
                String name = String.valueOf(d.getProductName());
                EventLog.add(ResumeService.this, "Bluetooth media disconnected: " + name);
                if (isBox(name)) {
                    // Normal for a box: the phone hands music over to Android Auto. That handover
                    // pauses the player, so keep watching through it.
                    if (watching) {
                        windowEnd = Math.max(windowEnd, SystemClock.elapsedRealtime() + HANDOVER_MS);
                        EventLog.add(ResumeService.this, "  handover to Android Auto; watching "
                                + HANDOVER_MS / 1000 + "s more");
                    }
                } else if (carOutput() == null) {
                    carBtAt = 0;
                    if (watching && !anyDevice) endWatch("car Bluetooth disconnected");
                }
            }
        }
    };

    private boolean isBox(String name) {
        String cfg = prefs().getString(KEY_BOXES, DEFAULT_BOXES);
        return !cfg.trim().isEmpty() && matches(name, cfg);
    }

    /** Bluetooth and Android Auto outputs, for the log. */
    private String describeOutputs() {
        StringBuilder sb = new StringBuilder();
        for (AudioDeviceInfo d : audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            String type;
            switch (d.getType()) {
                case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: type = "a2dp"; break;
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: type = "sco"; break;
                case AudioDeviceInfo.TYPE_REMOTE_SUBMIX: type = "submix"; break;
                case AudioDeviceInfo.TYPE_BUS: type = "bus"; break;
                default: continue;
            }
            if (sb.length() > 0) sb.append(", ");
            sb.append(type).append(':').append(d.getProductName());
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    private void onCarBluetoothConnected(boolean anyDevice) {
        long t = SystemClock.elapsedRealtime();
        carBtAt = t;
        // Watch for Android Auto closely for a while, in case its broadcast is late or missed.
        pollUntil = t + AA_AFTER_CONNECT_MS;
        handler.removeCallbacks(poll);
        handler.post(poll);

        startPkg = null;
        userChose = false;
        if (!prefs().getBoolean(KEY_START_ON_CONNECT, true)) return;
        String pkg = choosePlayer();
        if (pkg.isEmpty()) return;
        updatePlaying(audio.getActivePlaybackConfigurations());
        if (playing && !player.isPlaying(pkg)) {
            // Something you were already playing (an app not on the list, or one in another
            // profile, such as a cloned YouTube). Keep that instead of starting the player.
            String who = otherPlayingApp(pkg, 0);
            userChose = true;
            EventLog.add(this, (who != null ? who : "another app") + " is already playing; "
                    + "keeping it instead of starting " + pkg);
            startWatch(null, t + CONNECT_WINDOW_MS, anyDevice, -1);
            return;
        }
        startPkg = pkg;
        startWatch(pkg, t + CONNECT_WINDOW_MS, anyDevice, FIRST_PRESS_DELAY_MS);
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
        EventLog.add(this, "Android Auto state " + old + " -> " + s + " (" + why + "); outputs "
                + describeOutputs());
        if (old == 0 && s != 0) onProjectionStarted(false);
    }

    int carState() {
        return carState;
    }

    private void onProjectionStarted(boolean anyDevice) {
        long t = SystemClock.elapsedRealtime();
        if (carBtAt > 0 && t - carBtAt <= AA_AFTER_CONNECT_MS && userChose) {
            EventLog.add(this, "you chose what to play during this start; not starting "
                    + (startPkg != null ? startPkg : "the player"));
        } else if (carBtAt > 0 && t - carBtAt <= AA_AFTER_CONNECT_MS
                && prefs().getBoolean(KEY_START_ON_CONNECT, true)) {
            String pkg = startPkg != null ? startPkg : choosePlayer();
            if (!pkg.isEmpty()) {
                // Part of getting into the car: keep the player going through Android Auto's start.
                startWatch(pkg, t + WINDOW_MS, anyDevice, -1);
                return;
            }
        }
        if (!prefs().getBoolean(KEY_ENABLED, true)) return;
        boolean recent = lastPlayingAt > 0 && t - lastPlayingAt <= ARM_LOOKBACK_MS;
        if (!playing && !recent) {
            EventLog.add(this, "no media in the last " + ARM_LOOKBACK_MS / 1000 + "s; nothing to do");
            return;
        }
        startWatch(null, t + WINDOW_MS, anyDevice, -1);
    }

    // ---- watching --------------------------------------------------------------------------

    /**
     * @param firstPressDelay >= 0: press this long from now if not playing, without waiting for
     *     {@link #STOPPED_FOR_MS}; -1: only press once media has been stopped that long.
     */
    private void startWatch(String pkg, long end, boolean anyDevice, long firstPressDelay) {
        long t = SystemClock.elapsedRealtime();
        boolean extend = watching && (pkg == null ? watchPkg == null : pkg.equals(watchPkg));
        if (extend) {
            windowEnd = Math.max(windowEnd, end);
            this.anyDevice |= anyDevice;
            EventLog.add(this, "still watching; window extended to " + (windowEnd - t) / 1000 + "s");
            return;
        }
        watching = true;
        watchPkg = pkg;
        windowEnd = end;
        presses = 0;
        nextPressAt = firstPressDelay >= 0 ? t + firstPressDelay : 0;
        notPlayingSince = firstPressDelay >= 0 ? t - STOPPED_FOR_MS : 0;
        waitingLogged = false;
        lastPlayerState = null;
        watchStart = t;
        sawPlaying = false;
        otherSince = 0;
        this.anyDevice = anyDevice;
        EventLog.add(this, (pkg != null ? "keeping " + pkg + " playing" : "media "
                + (playing ? "is playing" : "stopped " + (t - stoppedSince) / 100 / 10.0 + "s ago")
                + "; resuming it if interrupted") + " for " + (end - t) / 1000 + "s");
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private boolean watchedIsPlaying() {
        if (watchPkg == null) {
            updatePlaying(audio.getActivePlaybackConfigurations());
            return playing;
        }
        String st = player.describe(watchPkg);
        if (!st.equals(lastPlayerState)) {
            lastPlayerState = st;
            EventLog.add(this, "  " + watchPkg + ": " + st);
        }
        return player.isPlaying(watchPkg);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            long t = SystemClock.elapsedRealtime();
            if (t > windowEnd) {
                endWatch("window ended");
                return;
            }
            if (watchedIsPlaying()) {
                notPlayingSince = 0;
                otherSince = 0;
                if (watchPkg != null) sawPlaying = true;
            } else {
                if (notPlayingSince == 0) {
                    notPlayingSince = watchPkg == null && stoppedSince > 0 ? stoppedSince : t;
                }
                // Did you start something else? Counted before the first press (the car's own
                // PLAY only comes ~5 s in) or once the watched app has played (then the car's
                // PLAY goes to it), so the car's PLAY reaching another app isn't taken for you.
                String other = watchPkg != null && (presses == 0 || sawPlaying)
                        ? otherMedia() : null;
                if (other == null) {
                    if (otherSince != 0) EventLog.add(ResumeService.this, "  other media stopped");
                    otherSince = 0;
                } else {
                    if (otherSince == 0) {
                        otherSince = t;
                        EventLog.add(ResumeService.this, "  " + other + " is playing");
                    }
                    if (t - otherSince >= OTHER_FOR_MS) {
                        userChose = true;
                        endWatch("you started " + other + "; leaving it alone");
                        return;
                    }
                }
                String def = prefs().getString(KEY_PLAYER, DEFAULT_PLAYER).trim();
                if (watchPkg != null && presses > 0 && !def.isEmpty() && !watchPkg.equals(def)
                        && !player.canResume(watchPkg)) {
                    // A recent app that ignores play (its player shut down or errored).
                    EventLog.add(ResumeService.this, "  " + watchPkg + " can't be resumed ("
                            + player.describe(watchPkg) + "); starting " + def + " instead");
                    watchPkg = def;
                    lastPlayerState = null;
                    presses = 0;
                    nextPressAt = t;
                    notPlayingSince = t - STOPPED_FOR_MS;
                }
                long wait = sawPlaying ? TAKEOVER_GRACE_MS : STOPPED_FOR_MS;
                if (otherSince == 0 && t - notPlayingSince >= wait && t >= nextPressAt
                        && presses < MAX_PRESSES) {
                    String dev = carOutput();
                    if (dev == null && !anyDevice) {
                        if (!waitingLogged) {
                            waitingLogged = true;
                            EventLog.add(ResumeService.this, "  not playing, but the media output "
                                    + "isn't the car (outputs " + describeOutputs() + "); not pressing play yet");
                        }
                    } else {
                        presses++;
                        nextPressAt = t + RETRY_GAP_MS;
                        EventLog.add(ResumeService.this, "  press play " + presses + "/"
                                + MAX_PRESSES + ", output " + (dev != null ? dev : "any"));
                        if (watchPkg != null) player.play(watchPkg, watchPkg.equals(
                                prefs().getString(KEY_PLAYER, DEFAULT_PLAYER).trim()));
                        else sendMediaButtonPlay();
                    }
                }
            }
            handler.postDelayed(this, TICK_MS);
        }
    };

    /**
     * Another app that is playing while the watched one isn't: a session of this user that
     * started playing during this watch, or else any media audio at all (which also covers apps
     * in other profiles). Null if none.
     */
    private String otherMedia() {
        String who = otherPlayingApp(watchPkg, watchStart);
        if (who != null) return who;
        updatePlaying(audio.getActivePlaybackConfigurations());
        return playing ? "another app" : null;
    }

    /** A session of this user, other than pkg's, playing since at least since. */
    private String otherPlayingApp(String pkg, long since) {
        for (Tracked tr : tracked.values()) {
            if (tr.playing && tr.playingSince >= since && !tr.c.getPackageName().equals(pkg)) {
                return tr.c.getPackageName();
            }
        }
        return null;
    }

    private void endWatch(String why) {
        if (!watching) return;
        watching = false;
        handler.removeCallbacks(tick);
        String now = watchPkg != null ? watchPkg + " " + player.describe(watchPkg)
                : "media " + (playing ? "playing" : "stopped");
        EventLog.add(this, "done (" + why + "): " + presses + " press(es); " + now);
    }

    // ---- test hooks ------------------------------------------------------------------------

    void simulate(String event, boolean anyDevice) {
        handler.post(() -> {
            EventLog.add(this, "simulated " + event + (anyDevice ? " (any output)" : ""));
            if (event.equals("bluetooth")) onCarBluetoothConnected(anyDevice);
            else onProjectionStarted(anyDevice);
        });
    }

    // ---- helpers ---------------------------------------------------------------------------

    /**
     * Where music would reach the car right now, or null if it would play on the phone:
     * a listed Bluetooth audio device (or box), or, while Android Auto is connected, a listed
     * box that is still connected by Bluetooth audio or its call link.
     */
    private String carOutput() {
        String cfg = prefs().getString(KEY_DEVICES, DEFAULT_DEVICES);
        AudioDeviceInfo[] outs = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        for (AudioDeviceInfo d : outs) {
            if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            String name = String.valueOf(d.getProductName());
            if (matches(name, cfg) || isBox(name)) return name;
        }
        if (carState == 2) {
            for (AudioDeviceInfo d : outs) {
                if (d.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue;
                String name = String.valueOf(d.getProductName());
                if (isBox(name)) return name + " via Android Auto";
            }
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

    private void sendMediaButtonPlay() {
        long now = SystemClock.uptimeMillis();
        audio.dispatchMediaKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
        audio.dispatchMediaKeyEvent(
                new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
    }
}
