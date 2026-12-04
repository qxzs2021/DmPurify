package com.musy.dmpurify;

import java.lang.reflect.Method;

/**
 * 加固自检探针（默认运行；只有"主动触发拦截页"那一步受 testGuard 控制）。
 *
 * 为什么需要：guard 一开，我们的 SupportInitProvider hook 直接返回 true，
 * 加固连初始化都不做，检测自然不会发生 —— 于是"拦没拦住"根本无法观察。
 *
 * 这个探针直接在 App 进程里做三件事，把结果打进日志：
 *   1) 逐个调用加固自己的检测函数（checkRoot / checkHookXposed / ...），
 *      看它到底认为环境干不干净（这些函数没被我们 hook，是真实结果）；
 *   2) 调用 SupportGuard.runAll(Context)，看我们的 hook 是否把它压成 0；
 *   3) 主动触发 SupportBlockActivity.launchBlock(1,1)：
 *      - 我们的 hook 生效 → 不会出现拦截页，日志里出现 BLOCKED launchBlock
 *      - hook 没生效     → 会真的弹出「安全防护已启动」锁定页
 *      这是唯一能 100% 证明"拦截链路有效"的办法。
 */
final class GuardProbe {

    private GuardProbe() {
    }

    static void run(final ClassLoader cl) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        probe(cl);
                    }
                }).start();
            }
        }, 3000L);
    }

    private static void probe(ClassLoader cl) {
        Dm.log("probe: ===== guard 自检开始 =====");
        try {
            Class<?> g = Class.forName("com.android.support.runtime.SupportGuard", false, cl);

            // 1) 逐个检测函数（未被我们 hook，反映真实判定）
            String[] checks = {
                    "checkRoot", "checkEmulator", "checkDebugger",
                    "checkHookXposed", "checkHookStack", "checkHookNativeMethod",
                    "checkHookClassLoader", "checkHookSystemProps",
                    "checkFridaPorts", "checkFridaThreads",
                    "checkTimingAnomaly", "doTlsMitmProbe",
            };
            for (String name : checks) {
                try {
                    Method m = g.getDeclaredMethod(name);
                    m.setAccessible(true);
                    Object r = m.invoke(null);
                    Dm.log("probe: " + name + " -> " + r);
                } catch (Throwable t) {
                    Dm.log("probe: " + name + " 调用失败 " + t);
                }
            }

            // 2) runAll：我们的 hook 应把它压成 0
            try {
                android.content.Context ctx = Dm.app();
                Method m = g.getDeclaredMethod("runAll", android.content.Context.class);
                m.setAccessible(true);
                Object r = m.invoke(null, ctx);
                Dm.log("probe: runAll(Context) -> " + r + "（被 hook 时应为 0）");
            } catch (Throwable t) {
                Dm.log("probe: runAll 调用失败 " + t);
            }

            // 3) 主动触发拦截页 —— 只有 testGuard=true 才做（可能真弹出锁定页）
            if (!Cfg.bool("testGuard", false)) {
                Dm.log("probe: 跳过 launchBlock 主动触发（配置 testGuard 未开启）");
                Dm.log("probe: ===== guard 自检结束 =====");
                return;
            }
            try {
                Class<?> b = Class.forName("com.android.support.runtime.SupportBlockActivity", false, cl);
                Method lb = b.getDeclaredMethod("launchBlock", int.class, int.class);
                lb.setAccessible(true);
                Dm.log("probe: 主动调用 launchBlock(1,1)，若随后无锁定页且出现 BLOCKED 日志 = 拦截成功");
                lb.invoke(null, 1, 1);
                Dm.log("probe: launchBlock 已返回（没被系统异常打断）");
            } catch (Throwable t) {
                Dm.log("probe: launchBlock 调用失败 " + t);
            }
        } catch (Throwable t) {
            Dm.log("probe: 自检失败 " + t);
        }
        Dm.log("probe: ===== guard 自检结束 =====");
    }
}