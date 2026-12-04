package com.trydent.aaresume;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Finds and starts one specific media app (Spotify by default, or one played recently). */
final class PlayerControl {
    private final Context ctx;
    private final Handler handler;
    private final ComponentName listener;
    /** This user's sessions found through media notifications (see ResumeService). */
    private final Supplier<List<MediaController>> extra;
    private MediaBrowser browser;

    PlayerControl(Context ctx, Handler handler, ComponentName listener,
            Supplier<List<MediaController>> extra) {
        this.ctx = ctx;
        this.handler = handler;
        this.listener = listener;
        this.extra = extra;
    }

    /**
     * The app's best media session in this user, or null if it has none right now. Apps such as
     * YouTube keep more than one session, so prefer one that is playing, then one that is paused,
     * then the most recently updated.
     */
    MediaController controller(String pkg) {
        MediaController best = null;
        int bestRank = -1;
        long bestAt = -1;
        try {
            List<MediaController> list = new ArrayList<>(ctx.getSystemService(
                    MediaSessionManager.class).getActiveSessions(listener));
            list.addAll(extra.get());
            for (MediaController c : list) {
                if (!pkg.equals(c.getPackageName())) continue;
                PlaybackState s = c.getPlaybackState();
                int rank = s == null ? 0 : isPlayingState(s.getState()) ? 3
                        : s.getState() == PlaybackState.STATE_PAUSED ? 2 : 1;
                long at = s == null ? 0 : s.getLastPositionUpdateTime();
                if (rank > bestRank || (rank == bestRank && at > bestAt)) {
                    best = c;
                    bestRank = rank;
                    bestAt = at;
                }
            }
        } catch (SecurityException e) {
            EventLog.add(ctx, "no access to media sessions: " + e.getMessage());
        }
        return best;
    }

    /** PLAYING, or on its way there. */
    boolean isPlaying(String pkg) {
        MediaController c = controller(pkg);
        PlaybackState s = c == null ? null : c.getPlaybackState();
        return s != null && isPlayingState(s.getState());
    }

    /**
     * Whether play can bring the app back: its session is playing or paused. A STOPPED, NONE or
     * ERROR session has released its player. YouTube does this a few minutes after being paused
     * in the background, leaving a session that ignores play.
     */
    boolean canResume(String pkg) {
        MediaController c = controller(pkg);
        PlaybackState s = c == null ? null : c.getPlaybackState();
        if (s == null) return false;
        int st = s.getState();
        if (!isPlayingState(st) && st != PlaybackState.STATE_PAUSED) return false;
        long a = s.getActions();
        return a == 0 || (a & (PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE)) != 0;
    }

    static boolean isPlayingState(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return true;
            default:
                return false;
        }
    }

    String describe(String pkg) {
        MediaController c = controller(pkg);
        if (c == null) return "no session";
        PlaybackState s = c.getPlaybackState();
        return s == null ? "no state" : stateName(s.getState());
    }

    /**
     * Press play on the app. Uses its live session if it has one; otherwise connects to its
     * media browser service (which starts the app) and plays through that; as a last resort
     * sends a media-button broadcast straight to the app.
     *
     * @param coldStart false: if the app has no session, skip its media browser (which may start
     *     something unrelated, such as a YouTube home feed) and only send the media button.
     */
    void play(String pkg, boolean coldStart) {
        MediaController c = controller(pkg);
        if (c != null) {
            c.getTransportControls().play();
            EventLog.add(ctx, "  play -> " + pkg + " via its media session");
            return;
        }
        if (!coldStart) {
            mediaButton(pkg, "no media session");
            return;
        }
        ComponentName svc = browserService(pkg);
        if (svc == null) {
            mediaButton(pkg, "no media browser service");
            return;
        }
        disconnectBrowser();
        final MediaBrowser[] holder = new MediaBrowser[1];
        holder[0] = new MediaBrowser(ctx, svc, new MediaBrowser.ConnectionCallback() {
            @Override
            public void onConnected() {
                MediaBrowser b = holder[0];
                new MediaController(ctx, b.getSessionToken()).getTransportControls().play();
                EventLog.add(ctx, "  play -> " + pkg + " via its media browser");
                // Keep the binding briefly so the app finishes starting, then let go.
                handler.postDelayed(() -> {
                    if (browser == b) disconnectBrowser();
                }, 10_000);
            }

            @Override
            public void onConnectionFailed() {
                if (browser == holder[0]) browser = null;
                mediaButton(pkg, "media browser refused");
            }

            @Override
            public void onConnectionSuspended() {
                if (browser == holder[0]) browser = null;
            }
        }, null);
        browser = holder[0];
        browser.connect();
    }

    void release() {
        disconnectBrowser();
    }

    private void disconnectBrowser() {
        if (browser != null) {
            try {
                browser.disconnect();
            } catch (RuntimeException ignored) {
            }
            browser = null;
        }
    }

    private ComponentName browserService(String pkg) {
        Intent i = new Intent("android.media.browse.MediaBrowserService").setPackage(pkg);
        List<ResolveInfo> found = ctx.getPackageManager().queryIntentServices(i, 0);
        for (ResolveInfo r : found) {
            return new ComponentName(r.serviceInfo.packageName, r.serviceInfo.name);
        }
        return null;
    }

    private void mediaButton(String pkg, String why) {
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            Intent i = new Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg)
                    .putExtra(Intent.EXTRA_KEY_EVENT,
                            new KeyEvent(now, now, action, KeyEvent.KEYCODE_MEDIA_PLAY, 0));
            ctx.sendBroadcast(i);
        }
        EventLog.add(ctx, "  play -> " + pkg + " via media-button broadcast (" + why + ")");
    }

    static String stateName(int s) {
        switch (s) {
            case PlaybackState.STATE_NONE: return "none";
            case PlaybackState.STATE_STOPPED: return "stopped";
            case PlaybackState.STATE_PAUSED: return "paused";
            case PlaybackState.STATE_PLAYING: return "playing";
            case PlaybackState.STATE_BUFFERING: return "buffering";
            case PlaybackState.STATE_CONNECTING: return "connecting";
            case PlaybackState.STATE_ERROR: return "error";
            default: return "state " + s;
        }
    }
}
