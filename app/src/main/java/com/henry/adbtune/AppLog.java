package com.henry.adbtune;

import android.content.Context;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Logs to both logcat (tag "adbtune") and a small rolling file in filesDir. */
final class AppLog {
    static final String TAG = "adbtune";
    private static final long MAX_BYTES = 128 * 1024;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static volatile File logFile;
    private static volatile File prevFile;

    private AppLog() {}

    static void init(Context context) {
        synchronized (LOCK) {
            File dir = context.getFilesDir();
            logFile = new File(dir, "adbtune.log");
            prevFile = new File(dir, "adbtune.log.prev");
        }
    }

    static void d(String msg) {
        Log.d(TAG, safe(msg));
        append("D", msg, null);
    }

    static void i(String msg) {
        Log.i(TAG, safe(msg));
        append("I", msg, null);
    }

    static void w(String msg) {
        Log.w(TAG, safe(msg));
        append("W", msg, null);
    }

    static void w(String msg, Throwable t) {
        Log.w(TAG, safe(msg), t);
        append("W", msg, t);
    }

    static void e(String msg) {
        Log.e(TAG, safe(msg));
        append("E", msg, null);
    }

    static void e(String msg, Throwable t) {
        Log.e(TAG, safe(msg), t);
        append("E", msg, t);
    }

    private static String safe(String msg) {
        return msg == null ? "" : msg;
    }

    private static void append(String level, String msg, Throwable t) {
        File f = logFile;
        if (f == null) return;
        StringBuilder sb = new StringBuilder();
        synchronized (LOCK) {
            sb.append(FMT.format(new Date()))
              .append(" [p").append(android.os.Process.myPid()).append("] ")
              .append(level).append(" ").append(safe(msg)).append('\n');
            if (t != null) {
                sb.append("    ").append(Log.getStackTraceString(t)).append('\n');
            }
            try {
                if (f.length() > MAX_BYTES) {
                    File p = prevFile;
                    if (p != null) {
                        if (p.exists()) p.delete();
                        f.renameTo(p);
                    }
                }
                try (FileOutputStream out = new FileOutputStream(f, true)) {
                    out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (IOException ignored) {
            }
        }
    }

    static String tail(int maxChars) {
        synchronized (LOCK) {
            StringBuilder out = new StringBuilder();
            String current = readTail(logFile, maxChars);
            if (current.length() < maxChars && prevFile != null && prevFile.exists()) {
                String older = readTail(prevFile, maxChars - current.length());
                if (!older.isEmpty()) out.append(older);
            }
            out.append(current);
            return out.length() == 0 ? "(no log entries yet)" : out.toString();
        }
    }

    private static String readTail(File f, int maxChars) {
        if (f == null || !f.exists() || maxChars <= 0) return "";
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length();
            if (len == 0) return "";
            long start = Math.max(0, len - maxChars);
            raf.seek(start);
            byte[] buf = new byte[(int) (len - start)];
            raf.readFully(buf);
            String s = new String(buf, StandardCharsets.UTF_8);
            if (start > 0) {
                int nl = s.indexOf('\n');
                if (nl >= 0) s = s.substring(nl + 1);
            }
            return s;
        } catch (IOException e) {
            return "(could not read log: " + e.getMessage() + ")";
        }
    }

    static void clear() {
        synchronized (LOCK) {
            if (logFile != null && logFile.exists()) logFile.delete();
            if (prevFile != null && prevFile.exists()) prevFile.delete();
        }
    }
}
