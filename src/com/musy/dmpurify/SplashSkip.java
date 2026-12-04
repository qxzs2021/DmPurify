package com.musy.dmpurify;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Method;

/**
 * 启动页自动跳过（原模块 XposedInit.startWatch 的等价静态实现）。
 *
 * 原理（1.0.11 静态分析结论）：
 *   SplashState.Loading --onEnter--> Showing.Brand --Enter--> Finished
 *   只有状态变成 SplashState$Finished，Compose 的 LaunchedEffect 才会调
 *   onFinished() 离开启动页。应用自己"倒计时结束/进入"走的就是往状态机
 *   派发 SplashAction$Enter。
 *
 * 所以这里盯着 ViewModel 的 state：
 *   - 一旦看到 Showing.Brand，就反射派发 SplashAction$Enter（等于正常走完）；
 *   - 新用户引导（SplashConfig$NewUserGuide）默认不跳，交给应用处理；
 *   - delayMs 可控延迟；20 秒没结果就放弃。
 *
 * 与原模块的区别只有一处：改成按 ViewModel 实例去重（原模块按"代"去重），
 * 因为我们是从构造函数里直接插桩，同一个实例可能被多次调用入口。
 */
final class SplashSkip {

    private static final String CLS_ENTER =
            "com.yy.myuko.shared.presentation.screen.splash.SplashAction$Enter";
    private static final String CLS_FINISHED =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Finished";
    private static final String CLS_BRAND =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Showing$Brand";
    private static final String CLS_SHOWING_AD =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Showing$Ad";

    private static final long POLL_MS = 50L;
    private static final long TIMEOUT_MS = 20000L;

    /** 每次新实例换代，老循环自动退出 */
    private static volatile long generation = 0L;
    /** 已经盯住的实例，重复入口直接忽略 */
    private static volatile Object watched;

    private SplashSkip() {
    }

    static void start(final Object vm) {
        if (vm == null) {
            return;
        }
        synchronized (SplashSkip.class) {
            if (watched == vm) {
                return;
            }
            watched = vm;
        }
        if (!Prefs.getBool("splashEnabled", false)) {
            Dm.log("splash skip disabled by cfg");
            return;
        }
        final long myGen = ++generation;
        final long delayMs = Math.max(0L, Prefs.getLong("delayMs", 0L));
        final boolean skipFirstLaunch = Prefs.getBool("skipFirstLaunch", false);
        final Handler handler = new Handler(Looper.getMainLooper());
        final long startedAt = SystemClock.uptimeMillis();

        Dm.log("watching splash vm, delay=" + delayMs + "ms");

        handler.post(new Runnable() {
            long brandSeenAt = -1L;
            boolean dispatched = false;
            boolean finishedLogged = false;

            @Override
            public void run() {
                if (myGen != generation) {
                    return; // 已经有了更新的实例，本次循环退出
                }
                long now = SystemClock.uptimeMillis();
                if (now - startedAt > TIMEOUT_MS) {
                    Dm.log("splash: timeout, give up");
                    return;
                }
                try {
                    String stateName = currentStateName(vm);
                    if (CLS_FINISHED.equals(stateName)) {
                        if (!finishedLogged) {
                            finishedLogged = true;
                            Dm.log("splash finished"
                                    + (dispatched ? " (by port)" : " (by app)"));
                        }
                        return;
                    }
                    if (CLS_BRAND.equals(stateName)) {
                        if (brandSeenAt < 0) {
                            brandSeenAt = now;
                        }
                        if (!dispatched && now - brandSeenAt >= delayMs) {
                            if (!skipFirstLaunch && isNewUserGuide(vm)) {
                                Dm.log("new-user guide detected, "
                                        + "leave it to the app (skipFirstLaunch=false)");
                                return;
                            }
                            dispatchEnter(vm);
                            dispatched = true;
                        }
                    } else if (CLS_SHOWING_AD.equals(stateName)) {
                        // 启动广告态（"广告加载中"遮罩）。全新账号首次进入会在这里
                        // 卡约 3 秒等广告加载/播放完才进主界面 —— 这个"广告加载中
                        // 硬控"正是用户遇到的。直接派发 Enter 跳过它，等同点了跳过。
                        // 注意：这条分支里 brandSeenAt 可能还是 -1（没经过 Brand 态），
                        // 所以计时基准要退回 startedAt，否则 delayMs 形同虚设。
                        long anchor = brandSeenAt >= 0 ? brandSeenAt : startedAt;
                        if (!dispatched && now - anchor >= delayMs) {
                            dispatchEnter(vm);
                            dispatched = true;
                            Dm.log("splash: entered Ad state, dispatched Enter to skip ad");
                        }
                        // 不再每个 tick 都刷日志（50ms 一条会刷爆 logcat）
                    }
                } catch (Throwable t) {
                    Dm.log("splash poll error: " + t);
                }
                handler.postDelayed(this, POLL_MS);
            }
        });
    }

    /** 读 SplashViewModel.getState().getValue() 的类名 */
    private static String currentStateName(Object vm) throws Throwable {
        Object flow = callNoArg(vm, "getState");
        if (flow == null) {
            return null;
        }
        Object cur = callNoArg(flow, "getValue");
        return cur == null ? null : cur.getClass().getName();
    }

    /** 当前 Brand 状态是否属于新用户引导 */
    private static boolean isNewUserGuide(Object vm) {
        try {
            Object flow = callNoArg(vm, "getState");
            Object cur = callNoArg(flow, "getValue");
            if (cur == null) {
                return false;
            }
            Object cfg = callNoArg(cur, "getConfig");
            if (cfg == null) {
                return false;
            }
            return cfg.getClass().getSimpleName().contains("NewUserGuide");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 向状态机派发 SplashAction$Enter（等价于应用自己"进入/倒计时结束"） */
    private static void dispatchEnter(Object vm) throws Throwable {
        ClassLoader cl = vm.getClass().getClassLoader();
        Class<?> enterClass = Class.forName(CLS_ENTER, false, cl);
        Object enter = enterClass.getField("INSTANCE").get(null);

        Method dispatch = null;
        for (Class<?> c = vm.getClass(); c != null && dispatch == null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if ("invoke".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    dispatch = m;
                    break;
                }
            }
        }
        if (dispatch == null) {
            throw new NoSuchMethodException("SplashViewModel.invoke(Object) not found");
        }
        dispatch.setAccessible(true);
        dispatch.invoke(vm, enter);
        Dm.log("dispatched SplashAction$Enter");
    }

    private static Object callNoArg(Object target, String name) throws Throwable {
        Method m = target.getClass().getMethod(name);
        m.setAccessible(true);
        return m.invoke(target);
    }
}