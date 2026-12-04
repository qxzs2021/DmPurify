package com.musy.dmpurify.core;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.lang.reflect.Method;
import java.util.Locale;

import android.content.Context;
import android.os.Looper;
import android.util.Log;

import de.robv.android.xposed.XposedBridge;

/**
 * 统一日志系统。
 *
 * 每条日志同时输出到：logcat、LSPosed 日志、共享存储文件
 * （宿主私有目录 filesDir/log.txt，不需要任何存储权限）。
 * 文件超过 512KB 自动轮转为 log.1.txt，避免无限增长。
 *
 * 等级：DEBUG &lt; INFO &lt; WARN &lt; ERROR。文件里每行带 [D]/[I]/[W]/[E] 前缀，
 * 供日志界面按等级过滤。
 *
 * 进程标识：自动区分模块进程(M)与目标应用进程(A)，
 * 因为设置界面和 Hook 分属两个进程，都要落同一份日志文件。
 *
 * 敏感信息（账号、Token、Cookie）不允许调用本类写入。
 */
public final class XLog {

    public static final int DEBUG = 0;
    public static final int INFO = 1;
    public static final int WARN = 2;
    public static final int ERROR = 3;

    // 日志文件统一落到宿主私有目录，不再走公共存储（/sdcard），
    // 避免寄生 LSP 下多进程/权限导致读写失败。拿不到 Context 时返回 null，
    // 调用方据此降级为只写 logcat。
    private static File baseDir() {
        return ConfigStore.privateDir();
    }

    private static File logFileInternal() {
        File d = baseDir();
        return d == null ? null : new File(d, "log.txt");
    }

    private static File logFileOld() {
        File d = baseDir();
        return d == null ? null : new File(d, "log.1.txt");
    }

    private static final long MAX_BYTES = 512L * 1024L;

    /** 文件日志最低等级（DEBUG 也落盘，供日志页完整筛选） */
    private static volatile int sFileLevel = DEBUG;

    private static final Object LOCK = new Object();
    // 文件日志失败退避：失败次数越多重试间隔越长，但永不永久关闭。
    // （旧版 sFileOk=false 一次 IO 异常就永久停写，还连带丢掉 LSPosed 日志，已废弃。）
    private static volatile int sFileFailStreak = 0;
    private static volatile long sFileRetryAt = 0L;
    private static final long RETRY_STEP_MS = 500L;
    private static final long RETRY_MAX_MS = 30_000L;

    // ------------------------------------------------------------ 异步落盘
    // 主线程绝不能同步写日志文件：宿主无存储权限时，启动早期的文件 IO 会长时间阻塞，
    // 表现为「日志打到某一行就断」，后续初始化步骤全部没机会执行。

    private static final java.util.concurrent.BlockingQueue<Runnable> sLogQueue =
            new java.util.concurrent.LinkedBlockingQueue<Runnable>();
    /** 积压上限：超过只丢弃文件日志，LSPosed 日志照常写，避免内存膨胀又丢诊断信息 */
    private static final int MAX_PENDING = 4096;

    static {
        Thread writer = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    Runnable item;
                    try {
                        item = sLogQueue.take();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (item == null) return;
                    try {
                        item.run();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }, "dmpurify-log-writer");
        writer.setDaemon(true);
        writer.start();
    }

    /** 进程标识：M=模块进程，A=目标应用进程（懒加载，缓存） */
    private static volatile String sProc = null;

    private static final SimpleDateFormat TF =
            new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    private XLog() {
    }

    // ------------------------------------------------------------ 公共 API

    public static void d(String tag, String msg) {
        write(DEBUG, tag, msg, null);
    }

    public static void i(String tag, String msg) {
        write(INFO, tag, msg, null);
    }

    public static void w(String tag, String msg) {
        write(WARN, tag, msg, null);
    }

    public static void e(String tag, String msg) {
        write(ERROR, tag, msg, null);
    }

    public static void e(String tag, String msg, Throwable t) {
        write(ERROR, tag, msg, t);
    }

    public static int getLevel() {
        return sFileLevel;
    }

    public static void setLevel(int level) {
        sFileLevel = level;
    }

    public static File logFile() {
        return logFileInternal();
    }

    public static long fileSize() {
        try {
            File f = logFileInternal();
            return f == null ? 0 : f.length();
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 清空日志文件（日志界面「清空」用）。 */
    public static boolean clearFile() {
        synchronized (LOCK) {
            try {
                if (!ensureDir()) {
                    return false;
                }
                File f = logFileInternal();
                if (f == null) return false;
                new FileWriter(f, false).close();
                return true;
            } catch (Throwable t) {
                return false;
            }
        }
    }

    // ------------------------------------------------------------ 实现

    private static String proc() {
        String p = sProc;
        if (p != null) {
            return p;
        }
        try {
            if (Looper.getMainLooper() == null) {
                sProc = "A";
                return p = "A";
            }
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            m.setAccessible(true);
            Context ctx = (Context) m.invoke(null);
            if (ctx != null
                    && "com.musy.dmpurify".equals(ctx.getPackageName())) {
                p = "M";
            } else {
                p = "A";
            }
        } catch (Throwable t) {
            p = "A";
        }
        sProc = p;
        return p;
    }

    private static void write(int level, String tag, String msg, Throwable t) {
        String line = msg == null ? "null" : msg;
        if (t != null) {
            line = line + " :: " + t.getClass().getName()
                    + ": " + t.getMessage();
        }
        Throwable t2 = t;

        // 1) logcat
        try {
            int pri = level == DEBUG ? Log.DEBUG
                    : level == WARN ? Log.WARN
                    : level == ERROR ? Log.ERROR : Log.INFO;
            Log.println(pri, tag, line);
        } catch (Throwable ignored) {
        }

        // 2) LSPosed 日志 + 3) 文件：全部丢给后台线程。
        // 这两步在宿主启动早期都可能长时间阻塞（LSPosed 日志通道未就绪、存储无权限），
        // 一旦同步执行，主线程就会停在「日志打完这一行」的地方，后续初始化全部走不到。
        final int lv = level;
        final String tg = tag;
        final String ln = line;
        final Throwable tr = t2;
        final boolean queueFull = sLogQueue.size() > MAX_PENDING;
        sLogQueue.offer(new Runnable() {
            @Override public void run() {
                // LSPosed 日志无条件写，绝不受文件日志失败/积压影响。
                try {
                    XposedBridge.log("[Dm" + levelChar(lv) + "][" + tg + "] " + ln);
                } catch (Throwable ignored) {
                }
                // 积压时只跳过文件日志（这条仍进队列，LSPosed 日志不丢）。
                if (queueFull || lv < sFileLevel) return;
                appendFile(levelChar(lv), tg, ln, lv == ERROR ? tr : null);
            }
        });
    }

    private static char levelChar(int level) {
        switch (level) {
            case DEBUG:
                return 'D';
            case WARN:
                return 'W';
            case ERROR:
                return 'E';
            default:
                return 'I';
        }
    }

    private static void appendFile(char lc, String tag, String line) {
        appendFile(lc, tag, line, null);
    }

    /** ERROR 级别带异常时把完整堆栈也落盘。 */
    private static void appendFile(char lc, String tag, String line, Throwable err) {
        // 退避期内跳过写盘，但到点自动恢复，不再永久关闭。
        if (inFileBackoff()) return;
        // 只做字符串拼接，不碰文件：文件写入全部交给后台线程。
        // 否则在宿主启动早期（无存储权限、存储链路尚未就绪）主线程会长时间阻塞。
        String content;
        try {
            content = TF.format(new Date()) + " [" + lc + "/" + proc() + "/" + tag + "] "
                    + (line == null ? "null" : line) + "\n";
            if (err != null) {
                StackTraceElement[] st = err.getStackTrace();
                for (int i = 0; i < st.length && i < 20; i++) {
                    content += TF.format(new Date()) + " [" + lc + "/" + proc() + "/" + tag
                            + "]     at " + st[i].toString() + "\n";
                }
            }
        } catch (Throwable t) {
            return;
        }
        // 本方法已由后台线程调用，直接同步写文件即可。
        appendFileSync(content);
    }

    /** 后台线程真正写文件的地方。 */
    private static void appendFileSync(String content) {
        synchronized (LOCK) {
            if (inFileBackoff()) return;
            try {
                // 启动早期可能还没有宿主 Context（私有目录拿不到），属于暂时性失败。
                if (!ensureDir()) {
                    noteFileFailure();
                    return;
                }
                File f = logFileInternal();
                if (f == null) {
                    noteFileFailure();
                    return;
                }
                if (f.length() > MAX_BYTES) {
                    // 轮转：log.txt → log.1.txt（旧的存在则直接覆盖）
                    File old = logFileOld();
                    if (old != null && old.exists()) {
                        old.delete();
                    }
                    if (old != null) f.renameTo(old);
                }
                BufferedWriter w = new BufferedWriter(new FileWriter(f, true));
                try {
                    w.write(content);
                } finally {
                    w.close();
                }
                // 写入成功：清零失败计数，恢复正常写盘。
                sFileFailStreak = 0;
                sFileRetryAt = 0L;
            } catch (Throwable t) {
                noteFileFailure();
            }
        }
    }

    /** 是否处于文件日志退避期（退避到点后自动放行，不会永久停写）。 */
    private static boolean inFileBackoff() {
        return sFileRetryAt > 0L && System.currentTimeMillis() < sFileRetryAt;
    }

    /** 记一次文件写失败，按指数退避设定下次重试时间，上限 30s。 */
    private static void noteFileFailure() {
        sFileFailStreak++;
        long delay = RETRY_STEP_MS * (1L << Math.min(sFileFailStreak, 6));
        if (delay > RETRY_MAX_MS) delay = RETRY_MAX_MS;
        sFileRetryAt = System.currentTimeMillis() + delay;
    }

    private static boolean ensureDir() {
        File d = baseDir();
        if (d == null) return false;
        if (d.exists()) {
            return d.isDirectory();
        }
        return d.mkdirs();
    }
}
