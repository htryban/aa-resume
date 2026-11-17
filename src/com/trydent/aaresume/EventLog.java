package com.trydent.aaresume;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Small on-disk event log so a drive can be reviewed in the app afterwards. */
final class EventLog {
    static final String TAG = "AAResume";
    private static final int MAX_LINES = 300;
    private static final String FILE = "events.log";

    private EventLog() {}

    static synchronized void add(Context ctx, String msg) {
        Log.i(TAG, msg);
        String stamp = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        List<String> lines = read(ctx);
        lines.add(stamp + "  " + msg);
        if (lines.size() > MAX_LINES) lines = lines.subList(lines.size() - MAX_LINES, lines.size());
        try {
            Files.write(file(ctx).toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Log.w(TAG, "event log write failed", e);
        }
    }

    static synchronized List<String> read(Context ctx) {
        File f = file(ctx);
        if (!f.exists()) return new ArrayList<>();
        try {
            return new ArrayList<>(Files.readAllLines(f.toPath(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    static synchronized void clear(Context ctx) {
        //noinspection ResultOfMethodCallIgnored
        file(ctx).delete();
    }

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), FILE);
    }
}
