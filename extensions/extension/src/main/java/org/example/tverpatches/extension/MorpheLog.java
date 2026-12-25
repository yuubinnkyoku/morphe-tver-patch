package org.example.tverpatches.extension;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.util.Log;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * On-device diagnostic log the user can copy from inside the app, so PiP
 * problems can be triaged without adb. Every event is mirrored to logcat
 * (TVerPipDebug) and appended to morphe_pip_debug.log in the app's external
 * files dir. The Morphe settings dialog gets a "ログをコピー" button that
 * puts the whole file on the clipboard.
 */
public final class MorpheLog {
    private static final String TAG = "TVerPipDebug";
    private static final String FILE_NAME = "morphe_pip_debug.log";
    private static final int MAX_BYTES = 256 * 1024;

    private MorpheLog() {}

    /** Append one timestamped event line to the file and logcat. */
    public static void event(Context context, String message) {
        if (message == null) {
            message = "null";
        }
        try {
            Log.i(TAG, message);
        } catch (Throwable ignored) {
        }
        if (context == null) {
            return;
        }
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) {
                dir = context.getFilesDir();
            }
            File file = new File(dir, FILE_NAME);
            trimIfNeeded(file);
            String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()) + " " + message + "\n";
            try (OutputStreamWriter w = new OutputStreamWriter(
                    new FileOutputStream(file, true), StandardCharsets.UTF_8)) {
                w.write(line);
            }
        } catch (Throwable error) {
            try {
                Log.w(TAG, "MorpheLog write failed: " + error);
            } catch (Throwable ignored) {
            }
        }
    }

    /** The whole log file, or a placeholder when nothing was recorded yet. */
    public static String readAll(Context context) {
        try {
            File dir = context.getExternalFilesDir(null);
            if (dir == null) {
                dir = context.getFilesDir();
            }
            File file = new File(dir, FILE_NAME);
            if (!file.exists() || file.length() == 0) {
                return "(MorpheLog: ログはまだありません)";
            }
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                byte[] buf = new byte[(int) file.length()];
                raf.readFully(buf);
                return new String(buf, StandardCharsets.UTF_8);
            }
        } catch (Throwable error) {
            return "MorpheLog read failed: " + error;
        }
    }

    /** Put the log on the system clipboard and confirm with a toast. */
    public static void copyToClipboard(Activity activity) {
        try {
            String text = readAll(activity);
            Object service = activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (service instanceof ClipboardManager) {
                ((ClipboardManager) service).setPrimaryClip(
                        ClipData.newPlainText("Morpheログ", text));
            }
            String note = text.startsWith("(MorpheLog") || text.startsWith("MorpheLog")
                    ? "ログはまだありません"
                    : "ログをコピーしました (" + text.length() + "文字)";
            Toast.makeText(activity, note, Toast.LENGTH_LONG).show();
            event(activity, "LOG_COPY: " + note);
        } catch (Throwable error) {
            try {
                Toast.makeText(activity, "コピー失敗: " + error, Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            event(activity, "LOG_COPY failed: " + error);
        }
    }

    /** Keep only the tail of an oversized log so it cannot grow forever. */
    private static void trimIfNeeded(File file) {
        try {
            if (!file.exists() || file.length() <= MAX_BYTES) {
                return;
            }
            try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
                long keep = MAX_BYTES / 2;
                long start = file.length() - keep;
                raf.seek(start);
                byte[] tail = new byte[(int) keep];
                raf.readFully(tail);
                int nl = new String(tail, StandardCharsets.UTF_8).indexOf('\n');
                if (nl >= 0) {
                    tail = java.util.Arrays.copyOfRange(tail, nl + 1, tail.length);
                }
                try (FileOutputStream fos = new FileOutputStream(file)) {
                    fos.write(tail);
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
