package io.github.qizhi.clusterrendertest;

import android.os.SystemClock;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;

import static io.github.qizhi.clusterrendertest.MainActivity.UTF8;

/** Append-only event log of the open report. Lines are "wall elapsed event key=value ...". */
final class Timeline {
    private static final Object LOCK = new Object();
    // Guarded by LOCK. Null while no report is open.
    private static File file;

    private Timeline() {}

    static void open(File dir) {
        synchronized (LOCK) {
            file = new File(dir, "timeline.txt");
        }
    }

    static void close() {
        synchronized (LOCK) {
            file = null;
        }
    }

    /** Values lose whitespace and control characters so that every line stays one record. */
    static void log(String event, Object... pairs) {
        StringBuilder line = new StringBuilder().append(System.currentTimeMillis()).append(' ')
                .append(SystemClock.elapsedRealtime()).append(' ').append(event);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            line.append(' ').append(pairs[i]).append('=').append(token(pairs[i + 1]));
        }
        line.append('\n');
        Log.i("ClusterRender", line.substring(0, line.length() - 1));
        synchronized (LOCK) {
            if (file == null) return;
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write(line.toString().getBytes(UTF8));
            } catch (IOException failure) {
                Log.e("ClusterRender", "Cannot write timeline", failure);
            }
        }
    }

    static String token(Object value) {
        if (value == null) return "null";
        String text = String.valueOf(value);
        StringBuilder clean = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            clean.append(c > ' ' && c != 127 ? c : '_');
        }
        return clean.toString();
    }

    /** Number of session_begin records, so that an interrupted session never reuses its index. */
    static int sessions(File dir) throws IOException {
        int begun = 0;
        File timeline = new File(dir, "timeline.txt");
        if (!timeline.isFile()) return 0;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(timeline), UTF8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] token = line.split(" ");
                if (token.length >= 3 && token[2].equals("session_begin")) begun++;
            }
        }
        return begun;
    }
}
