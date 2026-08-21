package com.rmtt.controller;

import android.content.Context;
import android.os.Build;
import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * 轻量文件日志：会话文件写入 logs/ 目录，保留最近5份；
 * 崩溃时先写堆栈再交给系统。
 */
public class Logger {

    private static File logFile;
    private static final Object LOCK = new Object();
    private static final SimpleDateFormat TSF = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.CHINA);

    public static File init(Context ctx) {
        try {
            File dir = new File(ctx.getExternalFilesDir(null), "logs");
            if (!dir.exists()) dir.mkdirs();
            rotate(dir);
            String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date());
            logFile = new File(dir, "log_" + stamp + ".txt");
            i("sys", "==== RMTT操控 v" + Updater.VERSION_NAME + " | "
                    + Build.MANUFACTURER + " " + Build.MODEL
                    + " | Android " + Build.VERSION.RELEASE
                    + " (API " + Build.VERSION.SDK_INT + ") ====");
            installCrashHandler();
        } catch (Exception ignored) {}
        return logFile;
    }

    public static File current() { return logFile; }

    public static void i(String tag, String msg) {
        write(TSF.format(new Date()) + " [" + tag + "] " + msg);
    }

    private static void write(String line) {
        if (logFile == null) return;
        synchronized (LOCK) {
            FileOutputStream fo = null;
            try {
                fo = new FileOutputStream(logFile, true);
                fo.write((line + "\n").getBytes("UTF-8"));
            } catch (Exception ignored) {
            } finally {
                try { if (fo != null) fo.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** 只保留最新 keepN-1 份旧日志 */
    private static void rotate(File dir) {
        File[] fs = dir.listFiles();
        if (fs == null || fs.length < 5) return;
        Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 4; i < fs.length; i++) fs[i].delete();
    }

    private static void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            i("CRASH", "thread=" + t.getName());
            write(android.util.Log.getStackTraceString(e));
            if (prev != null) prev.uncaughtException(t, e);
        });
    }
}
