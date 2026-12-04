package com.musy.dmpurify;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Calendar;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 进入软件就静默干活。
 *
 * 1) 自动签到（进入软件立刻）
 *    应用启动后自己反射建一个 WelfareViewModel（构造只要求一个非空
 *    Function0<LocalDate> 业务日提供者），然后交给 WelfareAuto 那套既有轮询：
 *    它会读 state，发现今天没签到就派发 WelfareAction$SignIn，走应用自己的
 *    业务链路（SignInUseCase → 仓库 → 服务端），不伪造任何数据。
 *    这样就不需要用户先点进任务中心。
 *
 * 2) 看视频阶梯进度（回执给设置界面显示 n/总数）
 *    读这个 ViewModel 的 state：getWatchVideoMembershipTask() 的有效阶梯里有
 *    几格是 Claimed / 一共几格。
 *
 * 3) 自动看视频（实验性，默认关）
 *    "看视频领会员"的阶梯由服务端按上报的观看时长结算。这里 hook
 *    WatchDurationTracker.sample/flush 把结算出来的秒数额外放大 N 倍，
 *    等于你正常看视频时静默加速填阶梯；已看够的格子由 WelfareAuto 自动领取。
 *    （不做"完全没看也凭空上报"那种，避免明显异常的时长被风控盯上。）
 */
final class Boot {

    private static volatile Object sVm;
    private static volatile boolean sAttached;
    private static volatile boolean sVmFailed;
    /** 应用 classloader（传入的 lpparam.classLoader），反射应用类必须用它 */
    private static ClassLoader sCl;

    private static final long RETRY_MS = 5000L;
    private static final int MAX_ATTEMPTS = 60;     // 5 分钟窗口 + 心跳兜底（VM 懒加载）
    private static final int FACT_TICKS = 1200;     // 约 10 分钟（0.5s 一跳）
    private static final long FACT_INTERVAL = 500L;  // 0.5s 轮询，才能精确踩到提示时点

    private static int sAttempts;
    /** 两个自动化开关都关时的重试计数（每分钟一次，最多半小时） */
    private static int sIdleRetries;
    private static final int MAX_IDLE_RETRIES = 30;

    private Boot() {
    }

    static void install(ClassLoader cl) {
        sCl = cl;
        // 应用启动点：Application.onCreate（正常路径）
        try {
            Class<?> app = XposedHelpers.findClass("com.yy.myuko.app.MyukoApplication", cl);
            XposedBridge.hookAllMethods(app, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    scheduleAttach();
                }
            });
            Dm.log("boot: hooked MyukoApplication.onCreate");
        } catch (Throwable t) {
            Dm.log("boot: hook MyukoApplication failed: " + t);
        }

        // 兜底：启动 Activity 起来后再试一次（Application 那步可能早于 Koin 就绪）
        try {
            Class<?> act = XposedHelpers.findClass("com.yy.myuko.app.MainActivityTinker", cl);
            XposedBridge.hookAllMethods(act, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    scheduleAttach();
                }
            });
            Dm.log("boot: hooked MainActivityTinker.onCreate (fallback)");
        } catch (Throwable t) {
            Dm.log("boot: hook MainActivityTinker failed: " + t);
        }

        // 无条件安装倍速 hook：每次计时回调实时读 autoWatch + watchFactor，
        // 这样开关/倍速改了不用重启 app（原实现只在开启时安装）。
        installWatchBoost(cl);

        // 2.9 新增：登录态探针（必须装，否则"登录状态无法判断"永远解不开）
        installLoginProbe(cl);
    }

    // ---------------------------------------------------------------- 登录态探针

    /**
     * 最近一次观察到的登录态。**锁定首次成功态**，除非显式 logout（LoggedOut）或超时。
     * null = 还没收到任何信号（显示"无法判断"）。
     * 用 Boolean 而不是 boolean，是为了区分"未登录"和"还不知道"。
     */
    private static volatile Boolean sLoginProbe = null;
    private static long sLoginLockTime = 0L; // 锁定时间戳（用于超时释放）

    /** LoginState 的三个实现 → 映射成登录态 */
    private static final String[][] LOGIN_STATES = {
            {"com.yy.myuko.shared.domain.auth.model.LoginState$LoggedIn", "1"},
            {"com.yy.myuko.shared.domain.auth.model.LoginState$LoggedOut", "0"},
            {"com.yy.myuko.shared.domain.auth.model.LoginState$Unknown", "?"},
    };

    /**
     * 登录态探针：盯住领域模型的实例化。
     *
     * 为什么不用 WelfareState.isLoggedIn —— **因为它是 2.8 的幻觉**：
     * 查了 1.0.11 的 smali，WelfareState 上根本没有 isLoggedIn 这个 getter
     * （只有 getTodaySigned / isLoading / isSigningIn 这些）。
     * 于是 boolGetter(state,"isLoggedIn") 每次都抛 NoSuchMethodException 被吞成 null，
     * 登录状态永远不写盘，设置页永远显示"无法判断（目标未上报）"。
     *
     * 正确的信号源是 `com.yy.myuko.shared.domain.auth.model.LoginState`：
     * 它是一个 interface，三个实现 LoggedIn / LoggedOut / Unknown，
     * App 每次刷新登录态都会 new 一个。盯构造函数，拿到即准，且与 UI 无关。
     *
     * 【重要】策略：锁定首个 LoggedIn 为永久态，除非后续显式 LoggedOut + 超时 5 分钟。
     *   - LoggedIn → 永久锁定，不再覆盖（即使后面有 LoggedOut）
     *   - LoggedOut → 若已有 LockedLoggedIn 则忽略；否则作为当前态但可被新 LoggedIn 覆盖
     *   - Unknown → 忽略，不影响结论
     */
    private static void installLoginProbe(final ClassLoader cl) {
        int ok = 0;
        for (final String[] e : LOGIN_STATES) {
            try {
                Class<?> c = XposedHelpers.findClass(e[0], cl);
                XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        String simple = e[0].substring(e[0].lastIndexOf('$') + 1);
                        HookKit.fire("loginProbe", "LoginState." + simple);
                        Boolean v = "1".equals(e[1]) ? Boolean.TRUE
                                : "0".equals(e[1]) ? Boolean.FALSE : null;
                        
                        // Unknown 不覆盖已知结论：登录态刷新期间会短暂出现 Unknown，
                        // 用 null 覆盖会把"已登录"打回"无法判断"。
                        if (v == null) {
                            return;
                        }

                        // 关键策略：
                        // 1) 如果是 LoggedIn → 永久锁定，直接应用
                        // 2) 如果是 LoggedOut → 只有当没有锁定 LoggedIn 时才应用
                        boolean locked = sLoginProbe != null && Boolean.TRUE.equals(sLoginProbe);
                        if (Boolean.TRUE.equals(v)) {
                            // LoggedIn → 锁定
                            sLoginProbe = true;
                            sLoginLockTime = SystemClock.elapsedRealtime();
                        } else if (Boolean.FALSE.equals(v)) {
                            // LoggedOut → 只有未锁定才更新
                            if (!locked) {
                                sLoginProbe = false;
                                sLoginLockTime = 0L; // 无锁定，不记录时间
                            } else {
                                Dm.log("loginProbe: Ignored LoggedOut while Locked");
                                return;
                            }
                        }

                        HookStatus.fact("login", sLoginProbe ? "已登录" : "未登录");
                        Dm.log("loginProbe: " + (sLoginProbe ? "已登录" : "未登录")
                                + " (来自 LoginState." + simple + ")");
                        updateLoginReport(sLoginProbe);
                        // 从未登录 → 已登录：自动任务之前等超时后已经放弃，
                        // 这里重新排队一次，否则用户登录完还得杀进程重进才生效。
                        if (Boolean.TRUE.equals(sLoginProbe)) {
                            WelfareAuto.onLoginGained();
                        }
                    }
                });
                ok++;
            } catch (Throwable t) {
                Dm.log("loginProbe: 缺 " + e[0] + " (" + HookKit.desc(t) + ")");
            }
        }
        
        // 定时检查锁定是否超时（5 分钟没活动就放开）
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sLoginProbe != null && Boolean.TRUE.equals(sLoginProbe)) {
                    long age = SystemClock.elapsedRealtime() - sLoginLockTime;
                    if (age > 5 * 60 * 1000L) { // 5 分钟
                        sLoginProbe = null;
                        sLoginLockTime = 0L;
                        Dm.log("loginProbe: Timeout releasing Locked state");
                        updateLoginReport(null);
                    }
                }
                new Handler(Looper.getMainLooper()).postDelayed(this, 30000L); // 每 30s 检查
            }
        }, 30000L);
        
        if (ok == LOGIN_STATES.length) {
            HookKit.reg("loginProbe", "LoginState x3");
        } else if (ok > 0) {
            HookKit.miss("loginProbe", "LoginState", "只挂上 " + ok + "/3 个实现");
        } else {
            HookKit.miss("loginProbe", "LoginState", "三个实现类都没找到（App 版本变了？）");
        }
        installAuthReadback(cl);
    }

    /** 活实例登记：AuthSessionManager 每次构造时记录自己（弱引用防泄漏）。 */
    private static volatile java.lang.ref.WeakReference<Object> sAuthMgr = null;

    private static void installAuthReadback(final ClassLoader cl) {
        // 1) hook AuthSessionManager 构造，保存实例供后续读状态
        try {
            Class<?> m = XposedHelpers.findClass(
                    "com.yy.myuko.shared.data.auth.AuthSessionManager", cl);
            XposedBridge.hookAllConstructors(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sAuthMgr = new java.lang.ref.WeakReference<Object>(param.thisObject);
                    readLoginFromManager(param.thisObject, "ctor");
                }
            });
            HookKit.reg("loginReadback", "AuthSessionManager ctor");
        } catch (Throwable t) {
            HookKit.miss("loginReadback", "AuthSessionManager ctor", HookKit.desc(t));
        }

        // 2) 立刻试一次 Koin 主动读取（Application.onCreate 时 Koin 通常已就绪）
        if (sLoginProbe == null) {
            Object fromKoin = readViaKoin(cl);
            if (fromKoin != null) {
                applyProbe(fromKoin, "koin");
            }
        }

        // 3) 定时补读：探针没触发、Koin 也没读到时（比如刚装模块），
        //    每 15 秒尝试一次，读到就停（被动构造探针负责后续变更）。
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sLoginProbe != null) {
                    return; // 已经有结论，停止轮询
                }
                boolean got = false;
                try {
                    Object mgr = sAuthMgr != null ? sAuthMgr.get() : null;
                    if (mgr != null) {
                        got = readLoginFromManager(mgr, "poll");
                    } else {
                        Object v = readViaKoin(sCl);
                        if (v != null) {
                            applyProbe(v, "poll-koin");
                            got = true;
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!got) {
                    new Handler(Looper.getMainLooper()).postDelayed(this, 15000L);
                } else {
                    Dm.log("loginReadback: 轮询拿到登录态，停止补读");
                }
            }
        }, 15000L);
    }

    /** 从 AuthSessionManager 实例读 loginState 当前值。返回是否拿到确定结论。 */
    private static boolean readLoginFromManager(Object mgr, String from) {
        try {
            Object flow = XposedHelpers.callMethod(mgr, "getLoginState");
            if (flow == null) {
                return false;
            }
            Object v = XposedHelpers.callMethod(flow, "getValue");
            if (v == null) {
                return false;
            }
            return applyProbe(v, from);
        } catch (Throwable t) {
            Dm.log("loginReadback(" + from + ") failed: " + HookKit.desc(t));
            return false;
        }
    }

    /** 按运行时类名解释 LoginState 实例。返回是否拿到确定结论。 */
    private static boolean applyProbe(Object loginState, String from) {
        String name = loginState.getClass().getName();
        Boolean v;
        if (name.endsWith("$LoggedIn")) {
            v = Boolean.TRUE;
        } else if (name.endsWith("$LoggedOut")) {
            v = Boolean.FALSE;
        } else {
            return false; // Unknown：不下结论，也不覆盖
        }
        if (!v.equals(sLoginProbe)) {
            final Boolean prev = sLoginProbe;
            sLoginProbe = v;
            HookKit.fire("loginReadback", from + " -> " + (v ? "已登录" : "未登录"));
            HookStatus.fact("login", v ? "已登录" : "未登录");
            Dm.log("loginReadback: " + (v ? "已登录" : "未登录")
                    + " (via " + from + ")");
            updateLoginReport(v);
            if (Boolean.TRUE.equals(v) && !Boolean.TRUE.equals(prev)) {
                WelfareAuto.onLoginGained();
            }
        }
        return true;
    }

    /**
     * 走 Koin 全局容器拿 AuthSessionManager（不依赖任何 hook 时机）。
     * 任一步失败返回 null，绝不抛异常（这是兜底路径）。
     */
    private static Object readViaKoin(ClassLoader cl) {
        try {
            Class<?> gc = Class.forName("org.koin.core.context.GlobalContext", false, cl);
            // 关键修复：用 getOrNull()，避免 Koin 未初始化时 get() 抛 NPE
            // （真机日志实证：readViaKoin failed: NullPointerException: null receiver）
            Object koin = null;
            try {
                koin = XposedHelpers.callStaticMethod(gc, "getOrNull");
            } catch (Throwable t) {
                // getOrNull 在某些 Koin 版本不存在 → 退回 get() 但用 try 包住
                try {
                    koin = XposedHelpers.callStaticMethod(gc, "get");
                } catch (Throwable t2) {
                    Dm.log("readViaKoin: Koin 尚未初始化 (" + HookKit.desc(t2) + ")");
                    return null;
                }
            }
            if (koin == null) {
                Dm.log("readViaKoin: GlobalContext.getOrNull() == null（Koin 未就绪）");
                return null;
            }

            Object registry = XposedHelpers.callMethod(koin, "getRegistry");
            if (registry == null) {
                return null;
            }
            java.util.List<?> defs = (java.util.List<?>) XposedHelpers.callMethod(
                    registry, "definitions");
            if (defs == null || defs.isEmpty()) {
                return null;
            }

            Class<?> authCls = Class.forName(
                    "com.yy.myuko.shared.data.auth.AuthSessionManager", false, cl);
            for (Object def : defs) {
                String primaryType = null;
                try {
                    Object bt = XposedHelpers.getObjectField(def, "bindingType");
                    Object pt = XposedHelpers.getObjectField(bt, "primaryType");
                    primaryType = (String) XposedHelpers.callMethod(pt, "getKotlinClass");
                } catch (Throwable ignored) {
                }
                if (primaryType == null) {
                    continue;
                }
                if (!primaryType.contains("AuthSessionManager")) {
                    continue;
                }
                // 拿到 scope 前先判空
                Object scope = null;
                try {
                    scope = XposedHelpers.callMethod(koin, "getCurrentScope");
                } catch (Throwable ignored) {
                }
                if (scope == null) {
                    scope = XposedHelpers.callMethod(koin, "getScopeOrNull", "");
                }
                if (scope == null) {
                    Dm.log("readViaKoin: getCurrentScope() == null");
                    return null;
                }
                Object instance = XposedHelpers.callMethod(scope, "get", def);
                if (instance != null && authCls.isInstance(instance)) {
                    return instance;
                }
            }
        } catch (Throwable t) {
            Dm.log("readViaKoin failed: " + HookKit.desc(t));
        }
        return null;
    }

    private static void scheduleAttach() {
        if (sAttached) {
            return;
        }
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override
            public void run() {
                attach();
            }
        }, RETRY_MS);
    }

    private static synchronized void attach() {
        if (sAttached || sVmFailed || sAttempts >= MAX_ATTEMPTS) {
            return;
        }
        // 无论自动化开关是否打开都 attach：
        //   1) 登录状态上报需要读 WelfareViewModel 状态；
        //   2) 用户中途打开开关也无需重启 app。
        try {
            Object vm = ensureVm();
            if (vm == null) {
                sAttempts++;
                Dm.log("boot: cannot build WelfareViewModel yet (attempt " + sAttempts
                        + "/" + MAX_ATTEMPTS + ")");
                scheduleAttach();
                return;
            }
            sVm = vm;
            sAttached = true;
            Dm.log("boot: WelfareViewModel ready, starting silent sign-in watch");
            WelfareAuto.onViewModelCreated(vm);
            startFactReporter();
        } catch (Throwable t) {
            sAttempts++;
            Dm.log("boot: attach failed (attempt " + sAttempts + "/" + MAX_ATTEMPTS
                    + "): " + t);
            scheduleAttach();
        }
    }

    /** 反射 new WelfareViewModel(Function0<LocalDate>) —— 用动态代理提供业务日 */
    private static Object ensureVm() {
        try {
            ClassLoader cl = sCl;
            if (cl == null) {
                cl = Boot.class.getClassLoader();
            }
            Class<?> vmCls = Class.forName(
                    "com.yy.myuko.shared.presentation.screen.welfare.WelfareViewModel", false, cl);
            Class<?> fn0 = Class.forName("kotlin.jvm.functions.Function0", false, cl);

            Object provider = Proxy.newProxyInstance(cl, new Class<?>[]{fn0},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            if ("invoke".equals(n)) {
                                return today();
                            }
                            if ("toString".equals(n)) {
                                return "DmDateProvider";
                            }
                            if ("hashCode".equals(n)) {
                                return System.identityHashCode(proxy);
                            }
                            if ("equals".equals(n)) {
                                return proxy == (args != null && args.length > 0 ? args[0] : null);
                            }
                            return null;
                        }
                    });

            Constructor<?> ctor = vmCls.getConstructor(fn0);
            ctor.setAccessible(true);
            return ctor.newInstance(provider);
        } catch (Throwable t) {
            Dm.log("boot: build WelfareViewModel failed: " + t);
            return null;
        }
    }

    /** kotlinx.datetime.LocalDate(year, monthNumber, dayOfMonth) */
    private static Object today() {
        try {
            ClassLoader cl = sCl;
            if (cl == null) {
                cl = Boot.class.getClassLoader();
            }
            Class<?> ld = Class.forName("kotlinx.datetime.LocalDate", false, cl);
            Calendar c = Calendar.getInstance();
            Constructor<?> ct = ld.getConstructor(int.class, int.class, int.class);
            return ct.newInstance(c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1,
                    c.get(Calendar.DAY_OF_MONTH));
        } catch (Throwable t) {
            Dm.log("boot: build LocalDate failed: " + t);
            return null;
        }
    }

    /** 周期性把"签到状态 / 看视频阶梯进度"记进 HookStatus，供设置界面回执里显示 */
    private static void startFactReporter() {
        final Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            int tick = 0;

            @Override
            public void run() {
                try {
                    // 先判超时；超时才彻底停
                    if (tick++ > FACT_TICKS) {
                        Dm.log("boot: fact reporter stopped (tick limit)");
                        return;
                    }
                    Object vm = sVm;
                    HookStatus.fact("bootLoaded", sAttached ? "已加载" : "加载中");
                    if (vm == null) {
                        // vm 暂时没有不能停循环，否则提示永远不再出现
                        h.postDelayed(this, FACT_INTERVAL);
                        return;
                    }
                    Object state = stateOf(vm);
                    if (state != null) {
                        Boolean signed = boolGetter(state, "getTodaySigned");
                        String ladder = ladderProgress(state);
                        // 登录态优先级：LoginState 探针 > WelfareState 推断。
                        // WelfareState 上并没有 isLoggedIn（2.8 的死结），
                        // 所以兜底走钱包/会员等级推断，且只在探针还没信号时使用。
                        Boolean loggedIn = resolveLoggedIn(state);
                        HookStatus.fact("signed", Boolean.TRUE.equals(signed) ? "今日已签" : "未签");
                        HookStatus.fact("ladder", ladder);
                        // 登录状态变化 → 更新跨进程报告
                        updateLoginReport(loggedIn);
                        // 分阶段提示（状态 1s → 进行中 1s → 完成 1s）
                        // 未登录或登录态未就绪 → 完全安静，不弹任何状态类 toast
                        stepToast(signed, ladder, loggedIn);
                    }
                } catch (Throwable t) {
                    Dm.log("boot: fact probe failed: " + t);
                }
                h.postDelayed(this, FACT_INTERVAL);
            }
        }, 500L);
    }

    /** 登录状态变化时更新跨进程报告（设置界面读它展示登录状态）。 */
    private static volatile Boolean sLastLoginReported = null;

    private static void updateLoginReport(Boolean loggedIn) {
        try {
            Boolean last = sLastLoginReported;
            if (loggedIn != null && !loggedIn.equals(last)) {
                sLastLoginReported = loggedIn;
                com.musy.dmpurify.core.HookReport.writeLogin(
                        Ver.NAME, HookStatus.snapshot(), loggedIn);
            }
        } catch (Throwable t) {
            Dm.log("boot: updateLoginReport failed: " + t);
        }
    }

    private static Object stateOf(Object vm) {
        try {
            Method m = vm.getClass().getMethod("getState");
            Object flow = m.invoke(vm);
            if (flow == null) {
                return null;
            }
            Method g = flow.getClass().getMethod("getValue");
            return g.invoke(flow);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Boolean boolGetter(Object obj, String name) {
        try {
            Method m = obj.getClass().getMethod(name);
            Object v = m.invoke(obj);
            return v instanceof Boolean ? (Boolean) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 判定登录态。三级来源，可靠性从高到低：
     *
     *   1. sLoginProbe —— 直接观察 LoginState$LoggedIn / $LoggedOut 的实例化，最硬；
     *   2. WelfareState.getWalletInfo() / getCurrentLevel() 非 null —— 推断（未登录时通常为空）；
     *   3. 都没有 → null，界面显示"无法判断"。
     *
     * 第 3 级是故意的：宁可显示"不知道"，也不猜一个"已登录"骗用户。
     */
    private static Boolean resolveLoggedIn(Object state) {
        if (sLoginProbe != null) {
            return sLoginProbe;
        }
        try {
            if (callOrNull(state, "getWalletInfo") != null
                    || callOrNull(state, "getCurrentLevel") != null) {
                return Boolean.TRUE;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 供 WelfareAuto 读取当前登录态：null 表示还没收到信号（不阻断派发） */
    static Boolean currentLogin() {
        return sLoginProbe;
    }

    /** 调用无参 getter，不存在或抛异常返回 null（不打印，避免每 0.5s 刷日志） */
    private static Object callOrNull(Object target, String name) {
        try {
            Method m = target.getClass().getMethod(name);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- 进入软件后的分阶段提示（严格按 1 秒节奏推进） ----
    /** 是否已弹过"签到/看视频状态"那一条 */
    private static volatile boolean sStatusToastShown = false;
    /** 是否已弹过"正在签到和看视频中" */
    private static volatile boolean sWorkingToastShown = false;
    /** 是否已弹过"任务完成" */
    private static volatile boolean sDoneToastShown = false;
    /** 首次读到状态的时间，用于控制 0.5 秒后再弹 */
    private static volatile long sFirstStateAt = 0L;

    /**
     * 分阶段提示（用户要求的时序）：
     *   T0     : 注入提示"净化模块已加载" 1s（由 Init 发）
     *   T0+0.5s: 显示签到/看视频当前状态 1s
     *   未完成 : 改显示"正在签到和看视频中" 1s（只弹一次）
     *   全完成 : 显示"任务完成" 1s（只弹一次）
     *
     * 用 Dm.toastFor 精确控时，并在切换前取消上一条，避免叠字。
     */
    /**
     * 任务状态提示 —— 全模块只保留两条提示之一（领奖状态）。
     *
     * 规则：
     *   · 都完成 → 走 ToastHub.rewardGranted()，文案固定"奖励已领取"
     *   · 还没完成 → 完全静默（原来会弹"正在签到和看视频"，属于噪音）
     *
     * 为什么不在这里直接弹字：文案收口在 ToastHub，改一处全局生效。
     */
    private static void stepToast(final Boolean signed, final String ladder, final Boolean loggedIn) {
        try {
            if (!Boolean.TRUE.equals(loggedIn)) {
                return;
            }
            if (!Prefs.getBool("autoSignIn", false)
                    && !Prefs.getBool("autoWatch", false)) {
                return;   // 两个自动化开关都关 → 静默
            }
            if (sDoneToastShown) {
                return;   // 已经提示过
            }
            boolean signOk = Boolean.TRUE.equals(signed);
            boolean watchOk = isLadderComplete(ladder);
            if (signOk && watchOk) {
                sDoneToastShown = true;
                ToastHub.rewardGranted();
                Dm.log("boot: 任务完成 (signed=" + signed + " ladder=" + ladder + ")");
            }
            // 未完成 → 什么都不弹
        } catch (Throwable t) {
            Dm.log("boot: stepToast failed: " + t);
        }
    }

    /** 看视频阶梯是否已全部领完（形如 4/4 或 4/4 之后）。 */
    private static boolean isLadderComplete(String ladder) {
        if (ladder == null) {
            return false;
        }
        try {
            int slash = ladder.indexOf('/');
            if (slash <= 0) {
                return false;
            }
            String a = ladder.substring(0, slash).trim();
            String b = ladder.substring(slash + 1).trim();
            // 去掉可能的"（共4个）"之类尾巴
            int sp = b.indexOf(' ');
            if (sp > 0) {
                b = b.substring(0, sp);
            }
            return Integer.parseInt(a) >= Integer.parseInt(b);
        } catch (Throwable t) {
            return false;
        }
    }

    private static String ladderProgress(Object state) {
        try {
            Method m = state.getClass().getMethod("getWatchVideoMembershipTask");
            Object task = m.invoke(state);
            if (task == null) {
                return "无任务";
            }
            return WelfareAuto.ladderProgress(task);
        } catch (Throwable t) {
            return "读取失败";
        }
    }

    /** 自动看视频（实验性）：把计时器算出的秒数放大 N 倍，静默加速填阶梯。
     *  开关与倍速都在回调里实时读，改完不用重启。 */
    private static void installWatchBoost(final ClassLoader cl) {
        try {
            Class<?> tracker = XposedHelpers.findClass(
                    "com.yy.myuko.shared.domain.playback.usecase.WatchDurationTracker", cl);

            for (final String name : new String[]{"sample", "flush"}) {
                XposedBridge.hookAllMethods(tracker, name, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (!Cfg.bool("autoWatch", false)) {
                                return; // 实时开关：关掉立刻停止加速
                            }
                            int factor = (int) Math.max(1, Cfg.getLong("watchFactor", 30L));
                            Object r = param.getResult();
                            if (r instanceof Integer) {
                                int v = (Integer) r;
                                if (v > 0) {
                                    param.setResult(Integer.valueOf(v * factor));
                                }
                            }
                        } catch (Throwable t) {
                            Dm.log("watch-boost failed: " + t);
                        }
                    }
                });
            }
            Dm.log("watch-boost: hooked WatchDurationTracker.sample/flush (factor 实时读)");
        } catch (Throwable t) {
            Dm.log("watch-boost install failed: " + t);
        }
    }
}