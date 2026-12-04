package com.musy.dmpurify;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 动漫共和国净化 v2.9（LSPosed）。
 *
 * 目标：`com.sdmnfowa.soad.p1`。不改包、不重签，全部运行期生效。
 *
 * 2.9 相对 2.8 的核心变化（针对"全部注册成功但全程不触发"）：
 *
 *  1) 状态不再说谎：所有 install 必须通过 HookKit 上报 REG / MISS / FIRE，
 *     Init.run() 不再无条件记 OK。没装上的会带上 ClassNotFound / NoSuchMethod 原因。
 *  2) 多进程分流：LSPosed 注入的是**整个 App 的所有进程**，
 *     2.8 只在 packageName 上做判断，等于子进程（:patch/:downloader/:kssdk_remote…）
 *     也装了一整套 UI hook，白跑还抢日志。现在主进程装全套，子进程只装
 *     Tinker 拦截 + 加固守卫（这两件在子进程里才有意义）。
 *  3) 懒加载补装：类没加载时不当作失败，登记到 HookKit 的 loadClass 门铃，
 *     类一被加载立刻补挂。
 *  4) 启动自检：把每个 hook 依赖的关键类探测一遍写进日志，一眼看出 App 版本是否变了。
 */
public class Init implements IXposedHookLoadPackage {

    /**
     * 旧版用 ThreadLocal 标记"这次调用来自 Application.attach 回调"，
     * 以此决定是否安装功能 hook。该设计已废弃：
     * attach 在 LSPosed 注入前多半已执行完毕，回调不触发就会让功能 hook 全部跳过。
     * 保留空实现仅为兼容 HostSettingsHooks 的调用点。
     */
    static void onApplicationAttached(XC_LoadPackage.LoadPackageParam param) {
        // 功能 hook 已由 handleLoadPackage 直接安装；这里不重复安装。
        // Context 相关初始化由 HostSettingsHooks 的 attach 回调负责（幂等）。
    }

    /** 支持的目标包名：多个版本/多个软件共用同一份配置。 */
    static final String[] TARGETS = {
            "com.sdmnfowa.soad.p1",   // 官方原版 / 内嵌净化版
    };

    /** 是否本模块的目标进程 */
    static boolean isTarget(String pkg) {
        if (pkg == null) {
            return false;
        }
        for (String t : TARGETS) {
            if (t.equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否主进程。
     *
     * 注意：XC_LoadPackage.packageName 对所有进程都是同一个包名，
     * 只有 processName 才带 `:xxx` 后缀。2.8 用 packageName 判断"是不是目标"，
     * 结果所有子进程都走进了全套 hook 安装。
     */
    static boolean isMainProcess(XC_LoadPackage.LoadPackageParam lp) {
        String p = lp.processName;
        return p == null || p.equals(lp.packageName);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!isTarget(lpparam.packageName)) {
            return;
        }
        final ClassLoader cl = lpparam.classLoader;
        HostSettingsHooks.install(lpparam);
        // 注意：这里**不能**再靠 ATTACH_DISPATCH 决定是否安装功能 hook。
        // Application.attach 在 LSPosed 注入前通常已经执行完毕，回调不触发，
        // ATTACH_DISPATCH 恒为 false → 功能 hook 全部被跳过（"界面能用、功能全不生效"）。
        // 现在改为：handleLoadPackage 本身就是可靠入口，直接安装；
        // Application.attach 回调仅用于补做"依赖 Context"的初始化（MMKV/默认配置）。
        final boolean main = isMainProcess(lpparam);

        Dm.log("======= DmPurify " + Ver.NAME + " loaded: " + lpparam.packageName
                + " process=" + lpparam.processName
                + (main ? " [MAIN]" : " [SUB]") + " =======");

        // ---------- 所有进程都装：关加固 ----------
        // 易盾的检测在任意进程都会跑，所以不能只在主进程装。
        // 所有进程都要装：Tinker 补丁在 :patch 子进程里也会加载
        run("tinker", new Runnable() {
            public void run() {
                TinkerBlock.install(cl);
            }
        });
        run("guard", new Runnable() {
            public void run() {
                GuardOff.install(cl);
            }
        });

        // 加固自检探针：仅当配置显式写 "testGuard":true 才运行。
        // 绝不能默认跑 —— 它会真实执行加固的检测函数，等于替加固做检测。
        if (Cfg.bool("testGuard", false)) {
            run("guardProbe", new Runnable() {
                public void run() {
                    GuardProbe.run(cl);
                }
            });
        }

        if (!main) {
            // 子进程到此为止：UI / 自动化 / 配置文件都不该在子进程做，
            // 否则多进程会同时写 config.json 与 hook_report.json，互相踩。
            Dm.log("sub-process: 只装 guard，跳过 UI、自动化与主进程状态报告");
            return;
        }

        // ---------- 以下仅主进程 ----------

        // 启动自检：把关键类是否存在写进日志。App 升个小版本，这里先红。
        selfCheck(cl);

        // 主进程配置探针；ConfigStore 只接受宿主 Context 并只读取宿主私有配置。
        try {
            java.util.Map<String, String> fc = FileCfg.loadAll();
            Dm.log("filecfg-probe: read=" + (fc != null)
                    + " path=" + com.musy.dmpurify.core.ConfigStore.activeConfigPath()
                    + " uid=" + android.os.Process.myUid()
                    + (fc != null ? " cfg=" + fc.toString() : ""));
        } catch (Throwable t) {
            Dm.log("filecfg-probe: exception=" + t);
        }

        run("splash", new Runnable() {
            public void run() {
                installSplash(cl);
            }
        });
        run("clean", new Runnable() {
            public void run() {
                HomeCleaner.install(cl);
            }
        });
        run("update", new Runnable() {
            public void run() {
                UpdateKiller.install(cl);
            }
        });
        run("reward", new Runnable() {
            public void run() {
                InstantReward.install(cl);
            }
        });
        run("overlay", new Runnable() {
            public void run() {
                OverlayKiller.install(cl);
            }
        });
        run("taskTab", new Runnable() {
            public void run() {
                TaskTab.install(cl);
            }
        });
        run("welfare", new Runnable() {
            public void run() {
                installWelfare(cl);
            }
        });
        run("boot", new Runnable() {
            public void run() {
                Boot.install(cl);
            }
        });
        run("cacheSize", new Runnable() {
            public void run() {
                CacheSizeFix.install(cl);
            }
        });

        // App 端配置缺失时自建一份默认配置（幂等，内部有二次校验，绝不覆盖已有配置）
        try {
            FileCfg.ensureDefaultOnAppSide();
        } catch (Throwable t) {
            Dm.log("init: ensureDefaultOnAppSide failed: " + t);
        }

        Dm.log("======= DmPurify " + Ver.NAME + " hooks ready =======");

        // 跨进程状态报告：写完设置界面才能看到真实的注册/触发/失败三态
        HookStatus.publish();

        // 注意：此时 MMKV 通常还没初始化为（Context 要等 Application.attach 之后才有），
        // 这里直接读配置会全部拿到默认值 false，日志严重误导。
        // 真正的配置快照在 onConfigReady() 里打印（Context 就绪后由 HostSettingsHooks 触发）。
        logConfigSnapshot("init(early, may be default)");
    }

    /**
     * 配置真正可读之后的收尾（由 HostSettingsHooks.initHostContext 调用）。
     *
     * 幂等：只执行一次。放在这里是因为 Init.handleLoadPackage 阶段
     * ConfigStore/MmkvStore 还没 Context，读任何键都只能是默认值。
     */
    private static volatile boolean sConfigReady;

    static void onConfigReady() {
        if (sConfigReady) return;
        sConfigReady = true;
        Dm.log("cfg-ready: store=" + com.musy.dmpurify.core.ConfigStore.activeConfigPath());
        logConfigSnapshot("cfg-ready");
        try {
            if (Cfg.bool("toast", false)) {
                ToastHub.moduleReady();
            }
        } catch (Throwable t) {
            Dm.log("cfg-ready: toast check failed: " + t);
        }
    }

    /** 打印当前开关快照；trigger 用于区分采样时机（早期/就绪后）。 */
    private static void logConfigSnapshot(String trigger) {
        try {
            Dm.log("cfg-snapshot[" + trigger + "]:"
                    + " blockTinker=" + Cfg.getBool("blockTinker", true)
                    + " toast=" + Cfg.getBool("toast", false)
                    + " hideTaskTab=" + Cfg.getBool("hideTaskTab", false)
                    + " autoWatch=" + Cfg.getBool("autoWatch", false)
                    + " autoSignIn=" + Cfg.getBool("autoSignIn", false)
                    + " splashEnabled=" + Cfg.getBool("splashEnabled", false)
                    + " hideVipRedeem=" + Cfg.getBool("hideVipRedeem", false)
                    + " hideContinueWatching=" + Cfg.getBool("hideContinueWatching", false)
                    + " hideVipBanner=" + Cfg.getBool("hideVipBanner", false)
                    + " hideWelfarePromo=" + Cfg.getBool("hideWelfarePromo", false));
        } catch (Throwable t) {
            Dm.log("cfg-snapshot[" + trigger + "] failed: " + t);
        }
    }

    /**
     * 启动自检：逐个探测 hook 依赖的类，结果直接进日志。
     *
     * 目的很单一——**App 一升级，这里立刻报红**。
     * 0.1 个小版本改动就可能把 Compose 方法名、广告适配器包名换掉，
     * 而"类找不到"在 2.8 里被吞成一条不起眼的日志。
     */
    private static void selfCheck(ClassLoader cl) {
        String[] keys = {
                Targets.SPLASH_VM,
                Targets.WELFARE_VIEW_MODEL,
                Targets.WELFARE_SCREEN_KT,
                Targets.WELFARE_STATE,
                Targets.HOME_PAGE_KT,
                Targets.VIP_REDEEM_KT,
                Targets.VIP_ROW_COMPONENT_KT,
                Targets.COMPONENT_SPACE,
                Targets.MAIN_ACTIVITY,
                "com.android.support.runtime.SupportGuard",
                "com.windmill.sdk.custom.WMAdBaseAdapter",
                "com.windmill.sdk.base.WMAdConnector",
        };
        int ok = 0;
        for (String k : keys) {
            try {
                Class.forName(k, false, cl);
                ok++;
            } catch (Throwable t) {
                Dm.log("selfcheck: MISSING " + k + " (" + HookKit.desc(t) + ")");
            }
        }
        Dm.log("selfcheck: " + ok + "/" + keys.length + " 个关键类存在");
    }

    /** 启动页：盯住 SplashViewModel，看到 Showing.Brand 就派发 SplashAction$Enter */
    private static void installSplash(final ClassLoader cl) {
        try {
            Class<?> vm = XposedHelpers.findClass(Targets.SPLASH_VM, cl);
            XposedBridge.hookAllConstructors(vm, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    // 第一行就打点：构造器一旦走到这里，说明 hook 真的挂上了。
                    HookKit.fire("splash", "SplashViewModel.<init>");
                    try {
                        SplashSkip.start(param.thisObject);
                    } catch (Throwable t) {
                        Dm.log("splash watch failed: " + t);
                    }
                }
            });
            HookKit.reg("splash", "SplashViewModel." + vm.getDeclaredConstructors().length + " 个构造器");
        } catch (Throwable t) {
            // 类不存在 → 登记补装，等它被加载时再挂（懒加载兜底）
            HookKit.miss("splash", "SplashViewModel", HookKit.desc(t));
            HookKit.retryWhenLoaded("splash", Targets.SPLASH_VM, "SplashViewModel", cl,
                    new Runnable() {
                        public void run() {
                            installSplash(cl);
                        }
                    });
        }
    }

    /**
     * 任务中心：WelfareViewModel 构造 + 福利页入口兜底。
     *
     * 2.8 在这里用 `m9144WelfareScreen` / `WelfareScreen_0vH8DBg` 两个**写死的方法名**
     * 做过滤，而 1.0.11 实际编译出来的是 `WelfareScreen-0vH8DBg`（连字符），
     * 于是那个兜底入口从来没挂上过，还一声不响。
     * 现在改成按**参数类型**识别：只要参数里有 WelfareViewModel，就是入口。
     */
    private static void installWelfare(final ClassLoader cl) {
        try {
            Class<?> vm = XposedHelpers.findClass(Targets.WELFARE_VIEW_MODEL, cl);
            XposedBridge.hookAllConstructors(vm, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    HookKit.fire("welfare", "WelfareViewModel.<init>");
                    try {
                        WelfareAuto.onViewModelCreated(param.thisObject);
                    } catch (Throwable t) {
                        Dm.log("welfare watch failed: " + t);
                    }
                }
            });
            HookKit.reg("welfare", "WelfareViewModel 构造器");
        } catch (Throwable t) {
            HookKit.miss("welfare", "WelfareViewModel", HookKit.desc(t));
            HookKit.retryWhenLoaded("welfare", Targets.WELFARE_VIEW_MODEL, "WelfareViewModel", cl,
                    new Runnable() {
                        public void run() {
                            installWelfare(cl);
                        }
                    });
        }

        // 福利页 Compose 入口兜底：按参数类型匹配，不依赖混淆后的方法名
        try {
            Class<?> kt = XposedHelpers.findClass(Targets.WELFARE_SCREEN_KT, cl);
            int hooked = 0;
            for (final Method m : kt.getDeclaredMethods()) {
                final int idx = indexOf(m.getParameterTypes(), Targets.WELFARE_VIEW_MODEL);
                if (idx < 0) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Object v = param.args[idx];
                        if (v == null) {
                            return;
                        }
                        HookKit.fire("welfareScreen", m.getName());
                        try {
                            WelfareAuto.onViewModelCreated(v);
                        } catch (Throwable ignored) {
                        }
                    }
                });
                hooked++;
                Dm.log("welfare: 屏入口已挂 " + m.getName() + " (arg#" + idx + ")");
            }
            if (hooked > 0) {
                HookKit.reg("welfareScreen", "WelfareScreen 入口 x" + hooked);
            } else {
                HookKit.miss("welfareScreen", "WelfareScreen",
                        "无任何方法接收 WelfareViewModel 参数");
            }
        } catch (Throwable t) {
            HookKit.miss("welfareScreen", "WelfareScreenKt", HookKit.desc(t));
        }
    }

    private static int indexOf(Class<?>[] params, String className) {
        for (int i = 0; i < params.length; i++) {
            if (className.equals(params[i].getName())) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 执行一个安装块。
     *
     * **不再无条件记 OK**：如果 install 内部已经通过 HookKit 上报过（REG/MISS/FAIL），
     * 这里就不覆盖；只有那种完全没上报的老模块，才兜底记一次 REG。
     */
    private static void run(String key, Runnable r) {
        try {
            r.run();
            if (!HookStatus.snapshot().containsKey(key)) {
                HookKit.reg(key, "installed (无显式上报)");
            }
        } catch (Throwable t) {
            HookKit.fail(key, "install", t);
        }
    }
}
