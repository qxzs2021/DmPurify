package com.musy.dmpurify;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.lang.reflect.Method;

import com.musy.dmpurify.core.XLog;

/** 日志门面：所有模块日志经此路由到 XLog（logcat + LSPosed + 文件）。 */
final class Dm {

    private Dm() {
    }

    static void log(String msg) {
        XLog.i("DmPurify", msg == null ? "null" : msg);
    }

    /** 带异常堆栈的错误日志。 */
    static void e(String msg, Throwable t) {
        XLog.e("DmPurify", msg == null ? "null" : msg, t);
    }

    /** 调试日志（默认不进文件，只进 logcat/LSPosed）。 */
    static void d(String msg) {
        XLog.d("DmPurify", msg == null ? "null" : msg);
    }

    /**
     * 弹提示。模块刚注入时还没有 Context 参数，用
     * ActivityThread.currentApplication() 反射拿（隐藏 API，失败就算了）。
     */
    static void toast(final String msg) {
        toast(msg, true);
    }

    /** 弹提示。long==true 用 LENGTH_LONG（约 3.5s）。 */
    static void toast(final String msg, final boolean longToast) {
        try {
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Context ctx = app();
                        if (ctx != null) {
                            Toast.makeText(ctx, msg, longToast
                                    ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT).show();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, 1500L);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 按指定毫秒数精确显示的 toast。
     *
     * Toast 只有 SHORT(~2s)/LONG(~3.5s) 两档，做不到"正好 1 秒"。
     * 用 SHORT 显示，ms 后主动 cancel()，实现精确时长；
     * 切换前取消上一条，保证时间线按顺序推进、不叠字。
     */
    private static Toast sCurrent = null;

    static void toastFor(final String msg, final long ms) {
        toastFor(msg, ms, 0);
    }

    private static void toastFor(final String msg, final long ms, final int attempt) {
        try {
            Handler h = new Handler(Looper.getMainLooper());
            h.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Context ctx = app();
                        if (ctx == null) {
                            if (attempt < 30) {
                                toastFor(msg, ms, attempt + 1);
                            } else {
                                d("toast skipped (no context): " + msg);
                            }
                            return;
                        }
                        cancelCurrent();
                        final Toast t = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT);
                        t.show();
                        sCurrent = t;
                        h.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    t.cancel();
                                    if (sCurrent == t) {
                                        sCurrent = null;
                                    }
                                } catch (Throwable ignored) {
                                }
                            }
                        }, Math.max(200L, ms));
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    static void cancelCurrent() {
        try {
            if (sCurrent != null) {
                sCurrent.cancel();
                sCurrent = null;
            }
        } catch (Throwable ignored) {
        }
    }

    static Context app() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            m.setAccessible(true);
            return (Context) m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
