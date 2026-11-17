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

import java.util.List;

/** Finds and starts one specific media app (Spotify by default), whether or not it is running. */
final class PlayerControl {
    private final Context ctx;
    private final Handler handler;
    private final ComponentName listener;
    private MediaBrowser browser;

    PlayerControl(Context ctx, Handler handler, ComponentName listener) {
        this.ctx = ctx;
        this.handler = handler;
        this.listener = listener;
    }

    /** The app's active media session in this user, or null if it has none right now. */
    MediaController controller(String pkg) {
        try {
            List<MediaController> list = ctx.getSystemService(MediaSessionManager.class)
                    .getActiveSessions(listener);
            for (MediaController c : list) {
                if (pkg.equals(c.getPackageName())) return c;
            }
        } catch (SecurityException e) {
            EventLog.add(ctx, "no access to media sessions: " + e.getMessage());
        }
        return null;
    }

    /** PLAYING, or on its way there. */
    boolean isPlaying(String pkg) {
        MediaController c = controller(pkg);
        PlaybackState s = c == null ? null : c.getPlaybackState();
        if (s == null) return false;
        switch (s.getState()) {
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
     */
    void play(String pkg) {
        MediaController c = controller(pkg);
        if (c != null) {
            c.getTransportControls().play();
            EventLog.add(ctx, "  play -> " + pkg + " via its media session");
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
