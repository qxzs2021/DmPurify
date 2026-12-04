package com.musy.dmpurify;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.lang.reflect.Method;

/**
 * 任务中心自动化：自动签到 + 自动领取已完成任务的奖励。
 *
 * 实现方式 = 模拟用户点击，不做任何数据伪造：
 *   UI 上的"签到"按钮最终调用
 *     AbsMviViewModel.invoke(WelfareAction$SignIn.INSTANCE)
 *   UI 上的"领取/去完成"按钮最终调用
 *     AbsMviViewModel.invoke(new WelfareAction$CompleteTask(task, nonce))
 *
 * 所以模块按真实状态派发同样的 Action，走应用自己的业务链路：
 *   SignInUseCase / CompleteTaskUseCase -> WelfareApi -> 服务端结算。
 *
 * ⚠ 明确不做的事：
 *   - 不伪造 ReportWatchDuration（看视频时长上报）
 *   - 不修改任务进度 / LadderStepStatus
 *   "看视频领会员"必须真实观看，模块只在你已经看够时自动点"领取"。
 */
final class WelfareAuto {

    private static final String TAG = "";

    /** 轮询间隔 */
    private static final long TICK_MS = 1000L;
    /** 首次等待（等网络/登录态回填） */
    private static final long SETTLE_MS = 2000L;
    /** 总等待上限：超过就放弃，避免常驻轮询 */
    private static final long MAX_WAIT_MS = 90000L;
    /** 动作之间的间隔，等服务端回包 + 状态刷新 */
    private static final long ACTION_GAP_MS = 1800L;

    /** 日志前缀带版本号，方便确认装的是哪一版 */
    static final String VERSION = "2.0";

    /** 每建一个 WelfareViewModel 就换代，旧循环自动退出 */
    private static volatile long generation = 0L;
    /** 已经盯住的实例：页面复用兜底会重复进这个入口，同一个实例只起一次 */
    private static volatile Object watched = null;
    /** 一次性诊断标志 */
    private static volatile boolean stateProbeLogged = false;

    // ---- 幂等状态：跨轮次记住"已经点过什么"，避免服务端刷新延迟导致重复派发 ----
    /** 今天是否已经派发过签到 */
    private static volatile boolean signInAttemptedToday = false;
    /** 看视频上一次领取过的阶梯指纹（已领的格子不再点） */
    private static volatile String lastWatchClaimFp = null;
    /** 已点过领取的任务 id */
    private static final java.util.Set<String> claimedTaskIds =
            java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
    private static volatile boolean signInSkipLogged = false;
    private static volatile boolean watchSkipLogged = false;
    private static volatile boolean watchAllDoneLogged = false;

    private WelfareAuto() {
    }

    /** 是否需要驱动福利自动化：自动签到或自动看视频任一开启即需要。
     *  （不再用独立的 autoWelfare 总闸——它未进 config，会拦死所有福利自动化。） */
    private static boolean welfareDesired() {
        return Prefs.getBool("autoSignIn", false) || Prefs.getBool("autoWatch", false);
    }

    /** 账号切换时重置"今天已经做过"的一次性标记，让新账号能重新签到/领奖。 */
    private static void resetAccountScopedState() {
        signInAttemptedToday = false;
        lastWatchClaimFp = null;
        signInSkipLogged = false;
        watchSkipLogged = false;
        watchAllDoneLogged = false;
        signInAttemptedToday = false;
        claimedTaskIds.clear();
    }

    /**
     * 登录态从"未登录"变为"已登录"时由 Boot 的探针调用。
     *
     * 场景：先开 App（未登录）→ 自动任务等满 MAX_WAIT_MS 后放弃 →
     * 用户这时才在福利页点登录。没有这个回调，必须杀进程重进才会再跑一遍。
     */
    static void onLoginGained() {
        final Object vm;
        synchronized (WelfareAuto.class) {
            vm = watched;
        }
        if (vm == null) {
            // 还没进过福利页：等 onViewModelCreated 自己启动就行
            return;
        }
        if (!welfareDesired()) {
            return;
        }
        // ++generation 会让上一轮还在跑的 step 立刻退出，避免两轮同时派发
        final long myGen = ++generation;
        final Handler handler = new Handler(Looper.getMainLooper());
        final long startedAt = SystemClock.uptimeMillis();
        Dm.log(TAG + "welfare: 登录态已就绪，重新排队自动任务");
        // 登录成功后服务端数据要刷一会儿，等 1.5s 再读，
        // 否则会读到登录前的旧状态（比如 todaySigned=false）导致重复签到。
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                step(vm, handler, myGen, startedAt, 0);
            }
        }, 1500L);
    }

    /** 福利页 ViewModel 建好后启动自动化轮询 */
    static void onViewModelCreated(final Object vm) {
        if (vm == null) {
            return;
        }
        synchronized (WelfareAuto.class) {
            if (watched == vm) {
                return; // 同一个实例已经盯上了
            }
            // 换了实例 = 大概率换号/重新登录：一次性幂等标记必须重置，
            // 否则新账号永远拿不到自动签到（signInAttemptedToday 会一直为 true）。
            if (watched != null) {
                resetAccountScopedState();
                Dm.log(TAG + "welfare: new vm instance -> reset account-scoped flags");
            }
            watched = vm;
        }
        Dm.log(TAG + "welfare: vm created (v" + VERSION + ")");
        if (!welfareDesired()) {
            Dm.log(TAG + "welfare: disabled by user");
            return;
        }
        final long myGen = ++generation;
        final Handler handler = new Handler(Looper.getMainLooper());
        final long startedAt = SystemClock.uptimeMillis();
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                step(vm, handler, myGen, startedAt, 0);
            }
        }, SETTLE_MS);
    }

    private static void step(final Object vm, final Handler handler,
                             final long myGen, final long startedAt,
                             final int actedCount) {        if (myGen != generation) {
            return; // 已有更新的实例
        }
        if (!welfareDesired()) {
            return;
        }
        long elapsed = SystemClock.uptimeMillis() - startedAt;
        if (elapsed > MAX_WAIT_MS) {
            if (actedCount == 0) {
                Dm.log(TAG + "welfare: gave up after "
                        + (MAX_WAIT_MS / 1000) + "s, nothing executed");
            }
            return;
        }

        try {
            Object state = getState(vm);
            if (state == null) {
                if (actedCount == 0 && elapsed < 15000) {
                    Dm.log(TAG + "welfare: state=null, waiting...");
                }
                retry(vm, handler, myGen, startedAt, actedCount);
                return;
            }

            // 登录态可能滞后于 ViewModel 创建，等待而不是放弃。
            // 优先用 Boot 的 LoginState 探针（真实信号），
            // 2.8 读的 WelfareState.isLoggedIn 在 1.0.11 上根本不存在，永远是 null。
            Boolean logged = Boot.currentLogin();
            if (logged == null) {
                logged = boolGetterOrNull(state, "isLoggedIn");
            }
            if (Boolean.FALSE.equals(logged)) {
                if (actedCount == 0 && elapsed < 30000 && elapsed % 5000 < TICK_MS) {
                    Dm.log(TAG + "welfare: not logged in yet ("
                            + (elapsed / 1000) + "s), waiting...");
                }
                retry(vm, handler, myGen, startedAt, actedCount);
                return;
            }
            if (logged == null && actedCount == 0 && !stateProbeLogged) {
                stateProbeLogged = true;
                Dm.log(TAG + "welfare: 登录态未就绪，先继续尝试（真未登录时服务端会拒绝）");
            }

            // isLoading 读不到时按 false 处理（不阻断）
            if (Boolean.TRUE.equals(boolGetterOrNull(state, "isLoading"))) {
                if (actedCount == 0 && elapsed < 30000) {
                    Dm.log(TAG + "welfare: still loading, waiting...");
                }
                retry(vm, handler, myGen, startedAt, actedCount);
                return;
            }

            // 1) 尚未签到 → 派发 SignIn
            if (Prefs.getBool("autoSignIn", false) && !todaySigned(state)) {
                if (signInAttemptedToday) {
                    // 今天已经派发过一次，服务端可能还在刷新，不再重复点
                    if (actedCount == 0 && !signInSkipLogged) {
                        signInSkipLogged = true;
                        Dm.log(TAG + "welfare: sign-in already dispatched once, skip");
                    }
                } else {
                    Object action = actionSingleton(vm, Targets.ACTION_SIGN_IN);
                    if (action != null && dispatch(vm, action)) {
                        signInAttemptedToday = true;
                        Dm.log(TAG + "welfare: dispatched SignIn");
com.musy.dmpurify.core.HookReport.noteRun("自动签到已派发");
                        retryLater(vm, handler, myGen, startedAt, actedCount + 1);
                        return;
                    }
                }
            }

            // 2) 看视频阶梯已看够 → 派发 CompleteTask 领取
            //    先看服务端是否已全部领完（阶梯里没有任何 Claimable），全领完就彻底不动
            if (Prefs.getBool("autoWatch", false)) {
                Object watchTask = watchVideoTask(state);
                if (watchTask != null) {
                    String fp = watchLadderFingerprint(watchTask);
                    if (fp != null && fp.equals(lastWatchClaimFp)) {
                        // 这一格已经领过（服务端尚未刷新），等待下一格
                        if (actedCount == 0 && !watchSkipLogged) {
                            watchSkipLogged = true;
                            Dm.log(TAG + "welfare: watch ladder step already claimed");
                        }
                    } else if (effectiveLadderHasClaimable(watchTask)) {
                        Object action = completeTaskAction(vm, watchTask);
                        if (action != null && dispatch(vm, action)) {
                            lastWatchClaimFp = fp;
                            Dm.log(TAG + "welfare: dispatched Claim(watch-video)");
com.musy.dmpurify.core.HookReport.noteRun("看视频奖励已派发");
                            retryLater(vm, handler, myGen, startedAt, actedCount + 1);
                            return;
                        }
                    } else if (!watchAllDoneLogged) {
                        watchAllDoneLogged = true;
                        Dm.log(TAG + "welfare: watch ladder fully claimed ("
                                + ladderProgress(watchTask) + ")");
                    }
                }
            }

            // 3) 其它可领取任务（默认关闭：用户只要求签到 + 看视频）
            if (Prefs.getBool("autoClaim", false)) {
                Object task = firstClaimableTask(state);
                if (task != null) {
                    String id = taskId(task);
                    if (id == null || !claimedTaskIds.contains(id)) {
                        Object action = completeTaskAction(vm, task);
                        if (action != null && dispatch(vm, action)) {
                            if (id != null) {
                                claimedTaskIds.add(id);
                            }
                            Dm.log(TAG + "welfare: dispatched CompleteTask");
                            retryLater(vm, handler, myGen, startedAt, actedCount + 1);
                            return;
                        }
                    }
                }
            }

            // 没有可做的事：已登录且状态就绪，收工
            if (actedCount > 0) {
                Dm.log(TAG + "welfare: done, executed " + actedCount + " action(s)");
            } else {
                Object wt = watchVideoTask(state);
                Dm.log(TAG + "welfare: nothing to do"
                        + " | todaySigned=" + boolGetterOrNull(state, "getTodaySigned")
                        + " | tasks=" + taskCount(state)
                        + " | watch=" + (wt == null ? "none" : ladderProgress(wt)));
            }
        } catch (Throwable t) {
            Dm.log(TAG + "welfare error: " + t);
            retry(vm, handler, myGen, startedAt, actedCount);
        }
    }

    private static void retry(final Object vm, final Handler handler,
                              final long myGen, final long startedAt, final int acted) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                step(vm, handler, myGen, startedAt, acted);
            }
        }, TICK_MS);
    }

    private static void retryLater(final Object vm, final Handler handler,
                                   final long myGen, final long startedAt, final int acted) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                step(vm, handler, myGen, startedAt, acted);
            }
        }, ACTION_GAP_MS);
    }

    private static Object getState(Object vm) {
        try {
            Method m = vm.getClass().getMethod("getState");
            m.setAccessible(true);
            Object flow = m.invoke(vm);
            if (flow == null) {
                return null;
            }
            Method g = flow.getClass().getMethod("getValue");
            g.setAccessible(true);
            return g.invoke(flow);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 当天是否已签到（服务端状态），读不到当 false 处理 */
    private static boolean todaySigned(Object state) {
        return Boolean.TRUE.equals(boolGetterOrNull(state, "getTodaySigned"));
    }

    /** 找到"看视频领会员"那个任务（应用自己的 getWatchVideoMembershipTask） */
    static Object watchVideoTask(Object state) {
        try {
            Method m = state.getClass().getMethod("getWatchVideoMembershipTask");
            m.setAccessible(true);
            return m.invoke(state);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 找第一个可领取任务（status == 2 或阶梯里有 Claimable） */
    private static Object firstClaimableTask(Object state) {
        try {
            Method m = state.getClass().getMethod("getVisibleTasks");
            m.setAccessible(true);
            Object list = m.invoke(state);
            if (!(list instanceof java.util.List)) {
                return null;
            }
            for (Object task : (java.util.List<?>) list) {
                if (isClaimable(task)) {
                    return task;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isClaimable(Object task) {
        try {
            Object status = task.getClass().getMethod("getStatus").invoke(task);
            if (status instanceof Integer && ((Integer) status) == 2) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        return effectiveLadderHasClaimable(task);
    }

    /**
     * 用应用自己的 TaskLadderKt.getEffectiveLadder(task) 取有效阶梯，
     * 再判断其中是否有 Claimable 的步骤（服务端认为"看够了，可领"）。
     */
    private static boolean effectiveLadderHasClaimable(Object task) {
        try {
            ClassLoader cl = task.getClass().getClassLoader();
            Class<?> kt = Class.forName(
                    "com.yy.myuko.shared.domain.welfare.model.TaskLadderKt", false, cl);
            Method get = null;
            for (Method m : kt.getDeclaredMethods()) {
                if ("getEffectiveLadder".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    get = m;
                    break;
                }
            }
            if (get == null) {
                return ladderHasClaimable(task);
            }
            get.setAccessible(true);
            return ladderHasClaimableOf(get.invoke(null, task));
        } catch (Throwable ignored) {
            return ladderHasClaimable(task);
        }
    }

    private static boolean ladderHasClaimable(Object task) {
        try {
            return ladderHasClaimableOf(
                    task.getClass().getMethod("getLadder").invoke(task));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean ladderHasClaimableOf(Object ladder) {
        if (ladder == null) {
            return false;
        }
        try {
            Object steps = ladder.getClass().getMethod("getSteps").invoke(ladder);
            if (!(steps instanceof java.util.List)) {
                return false;
            }
            for (Object step : (java.util.List<?>) steps) {
                Object st = step.getClass().getMethod("getStatus").invoke(step);
                if (st != null && String.valueOf(st).contains("Claimable")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static Object actionSingleton(Object vm, String className) {
        try {
            ClassLoader cl = vm.getClass().getClassLoader();
            Class<?> cls = Class.forName(className, false, cl);
            return cls.getField("INSTANCE").get(null);
        } catch (Throwable t) {
            Dm.log(TAG + "welfare: cannot build " + className + " -> " + t);
            return null;
        }
    }

    /** 构造 WelfareAction$CompleteTask(task, nonce)；nonce 用于服务端幂等去重 */
    private static Object completeTaskAction(Object vm, Object task) {
        if (task == null) {
            return null;
        }
        try {
            ClassLoader cl = vm.getClass().getClassLoader();
            Class<?> cls = Class.forName(Targets.ACTION_COMPLETE_TASK, false, cl);
            String nonce = java.util.UUID.randomUUID().toString().replace("-", "");
            for (java.lang.reflect.Constructor<?> c : cls.getDeclaredConstructors()) {
                Class<?>[] pts = c.getParameterTypes();
                if (pts.length == 2 && pts[0].isInstance(task) && pts[1] == String.class) {
                    c.setAccessible(true);
                    return c.newInstance(task, nonce);
                }
            }
            Dm.log(TAG + "welfare: CompleteTask ctor mismatch");
        } catch (Throwable t) {
            Dm.log(TAG + "welfare: build CompleteTask failed -> " + t);
        }
        return null;
    }

    /** 反射调用 AbsMviViewModel.invoke(A)，即 UI 点击最终走的那条路 */
    private static boolean dispatch(Object vm, Object action) {
        if (action == null) {
            return false;
        }
        try {
            Method invoke = null;
            for (Class<?> c = vm.getClass(); c != null && invoke == null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if ("invoke".equals(m.getName()) && m.getParameterTypes().length == 1) {
                        invoke = m;
                        break;
                    }
                }
            }
            if (invoke == null) {
                Dm.log(TAG + "welfare: invoke(Object) not found");
                return false;
            }
            invoke.setAccessible(true);
            invoke.invoke(vm, action);
            return true;
        } catch (Throwable t) {
            Dm.log(TAG + "welfare: dispatch failed -> " + t);
            return false;
        }
    }

    /** 任务唯一标识：优先 id，退化到 taskCode */
    private static String taskId(Object task) {
        if (task == null) {
            return null;
        }
        for (String g : new String[]{"getId", "getTaskCode", "getName"}) {
            try {
                Method m = task.getClass().getMethod(g);
                m.setAccessible(true);
                Object v = m.invoke(task);
                if (v != null) {
                    String s = String.valueOf(v);
                    if (!s.isEmpty()) {
                        return s;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    /**
     * 看视频阶梯指纹：把每一格的 index + 状态拼起来。
     * 领取成功后该格的 Claimable 会变成 Claimed，指纹随之改变，
     * 因此用"上次领取时的指纹"做去重，避免同格重复点。
     */
    private static String watchLadderFingerprint(Object task) {
        try {
            Object ladder = effectiveLadder(task);
            if (ladder == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            Object steps = ladder.getClass().getMethod("getSteps").invoke(ladder);
            if (steps instanceof java.util.List) {
                for (Object step : (java.util.List<?>) steps) {
                    Object idx = step.getClass().getMethod("getIndex").invoke(step);
                    Object st = step.getClass().getMethod("getStatus").invoke(step);
                    sb.append(idx).append(':').append(st).append(';');
                }
            }
            return sb.toString();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 阶梯进度，形如 "3/4"：已领格子数/总格子数 */
    static String ladderProgress(Object task) {
        try {
            Object ladder = effectiveLadder(task);
            if (ladder == null) {
                return "?";
            }
            Object total = ladder.getClass().getMethod("getTotal").invoke(ladder);
            Object steps = ladder.getClass().getMethod("getSteps").invoke(ladder);
            int claimed = 0;
            int n = 0;
            if (steps instanceof java.util.List) {
                java.util.List<?> list = (java.util.List<?>) steps;
                n = list.size();
                for (Object step : list) {
                    Object st = step.getClass().getMethod("getStatus").invoke(step);
                    if (st != null && String.valueOf(st).contains("Claimed")) {
                        claimed++;
                    }
                }
            }
            return claimed + "/" + n + " (total=" + total + ")";
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 取有效阶梯（应用自己的 getEffectiveLadder 优先） */
    private static Object effectiveLadder(Object task) {
        try {
            ClassLoader cl = task.getClass().getClassLoader();
            Class<?> kt = Class.forName(
                    "com.yy.myuko.shared.domain.welfare.model.TaskLadderKt", false, cl);
            for (Method m : kt.getDeclaredMethods()) {
                if ("getEffectiveLadder".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    m.setAccessible(true);
                    return m.invoke(null, task);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            return task.getClass().getMethod("getLadder").invoke(task);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int taskCount(Object state) {        try {
            Method m = state.getClass().getMethod("getVisibleTasks");
            m.setAccessible(true);
            Object list = m.invoke(state);
            return list instanceof java.util.List ? ((java.util.List<?>) list).size() : -1;
        } catch (Throwable t) {
            return -2;
        }
    }

    private static boolean boolGetter(Object obj, String getterName) {
        Boolean v = boolGetterOrNull(obj, getterName);
        return Boolean.TRUE.equals(v);
    }

    /**
     * 读布尔值：先试无参 getter（isXxx），失败再直接读同名字段（isXxx）。
     * 返回 null 表示读不到（区别于真的 false）。
     */
    private static Boolean boolGetterOrNull(Object obj, String getterName) {
        if (obj == null) {
            return null;
        }
        // 1) getter
        try {
            Method m = obj.getClass().getMethod(getterName);
            m.setAccessible(true);
            Object v = m.invoke(obj);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
            if (v instanceof java.util.concurrent.atomic.AtomicBoolean) {
                return ((java.util.concurrent.atomic.AtomicBoolean) v).get();
            }
        } catch (Throwable ignored) {
        }
        // 2) 直接读字段（同名）
        try {
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(getterName);
            f.setAccessible(true);
            Object v = f.get(obj);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
        }
        // 3) 字段名去掉 is/Is 前缀再试
        try {
            String bare = getterName;
            if (bare.startsWith("is") && bare.length() > 2) {
                bare = Character.toLowerCase(bare.charAt(2)) + bare.substring(3);
            }
            java.lang.reflect.Field f = obj.getClass().getDeclaredField(bare);
            f.setAccessible(true);
            Object v = f.get(obj);
            if (v instanceof Boolean) {
                return (Boolean) v;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
