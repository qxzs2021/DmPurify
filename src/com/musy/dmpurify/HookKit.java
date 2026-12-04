package com.musy.dmpurify;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Hook 安装的"唯一入口"——所有 hook 都必须经过这里，否则状态一定失真。
 *
 * 为什么需要这个类（2.8 的真实故障）：
 *   2.8 里每个 install() 自己 try/catch 并把异常吞成一条 Dm.log，
 *   而 Init.run() 只看"runnable 有没有往外抛"，于是无条件记 OK。
 *   结果：类找不到、方法签名变了、字段没了，全都表现为
 *   「Hook 注册成功 + 全程不触发」，一眼看不出到底断在哪一环。
 *
 * 这里把状态拆成三种，并且每一种都带**原因**：
 *
 *   REG  （注册成功）→ 只说明 hook 挂上去了
 *   FIRE （实际触发）→ 说明目标方法真的被调用过，才叫生效
 *   MISS （没装上）  → 带失败原因：ClassNotFound / NoSuchMethod / NoSuchField / 抛异常
 *
 * 另外提供延迟补装：类还没被加载（懒加载）时，先挂 ClassLoader.loadClass
 * 当"门铃"，类一出来立刻补装，而不是当作失败放弃。
 */
final class HookKit {

    private HookKit() {
    }

    // ---------------------------------------------------------------- 状态上报

    /**
     * 全局失败序号：每次 fail/miss/classMissing 自增。
     * 供 install 类判断"这一轮是否全部成功"，失败则留待下次重试补装。
     */
    private static final java.util.concurrent.atomic.AtomicInteger sFailSeq =
            new java.util.concurrent.atomic.AtomicInteger();
    static int failureCount() {
        return sFailSeq.get();
    }

    /** hook 已注册（挂上了） */
    static void reg(String key, String label) {
        HookStatus.note(key, true);
        Dm.log("REG   " + key + " <- " + label);
    }

    /** hook 没装上，带原因。**绝不能只写日志不上报**——那正是 2.8 的病根。 */
    static void miss(String key, String label, String why) {
        sFailSeq.incrementAndGet();
        HookStatus.noteFail(key, why);
        Dm.log("MISS  " + key + " <- " + label + " : " + why);
    }

    /** hook 安装过程中抛异常 */
    static void fail(String key, String label, Throwable t) {
        sFailSeq.incrementAndGet();
        String why = desc(t);
        HookStatus.noteFail(key, why);
        Dm.log("FAIL  " + key + " <- " + label + " : " + why);
    }

    /** 目标类不存在（会被登记为待补装） */
    static boolean classMissing(String key, String label, String clsName, Throwable t) {
        sFailSeq.incrementAndGet();
        String why = "ClassNotFound: " + clsName;
        HookStatus.noteFail(key, why);
        Dm.log("MISS  " + key + " <- " + label + " : " + why);
        return true;
    }

    /** 异常摘要：类型 + message，不带堆栈（堆栈进文件日志由 XLog.e 负责） */
    static String desc(Throwable t) {
        if (t == null) {
            return "unknown";
        }
        String n = t.getClass().getSimpleName();
        String m = t.getMessage();
        if (m == null || m.length() == 0) {
            return n;
        }
        if (m.length() > 90) {
            m = m.substring(0, 90) + "…";
        }
        return n + ": " + m;
    }

    // ---------------------------------------------------------------- 触发埋点

    /** 每个 key 的触发计数（用于"第一次必打、之后降噪"） */
    private static final Map<String, Integer> sFireCount = new HashMap<>();
    private static final Map<String, Long> sFireLastLog = new HashMap<>();
    /** 同一 key 的日志最小间隔：首次必打，之后 10 秒一条，避免刷爆日志 */
    private static final long FIRE_LOG_GAP_MS = 10000L;

    /**
     * 目标方法真的被调用了——这是"生效"的唯一证据。
     *
     * 必须放在每个 hook 回调的**第一行**，且在任何 if/return 之前，
     * 否则"因为开关关着所以没触发"和"hook 根本没挂上"又分不清了。
     */
    static void fire(String key, String detail) {
        int n;
        synchronized (sFireCount) {
            Integer old = sFireCount.get(key);
            n = old == null ? 1 : old + 1;
            sFireCount.put(key, n);
        }
        // 首次触发：升级为"已触发"，并立刻落盘报告，设置界面马上能看到
        if (n == 1) {
            HookStatus.markEntered(key);
            HookStatus.publish();
        }
        boolean log;
        synchronized (sFireLastLog) {
            long now = android.os.SystemClock.uptimeMillis();
            Long last = sFireLastLog.get(key);
            log = last == null || now - last >= FIRE_LOG_GAP_MS;
            if (log) {
                sFireLastLog.put(key, now);
            }
        }
        if (log) {
            Dm.log("FIRE  " + key + (detail == null ? "" : " <- " + detail)
                    + (n > 1 ? "  (#" + n + ")" : ""));
        }
    }

    /**
     * hook 勾到了、开关也开着 —— 即将真正执行动作。
     *
     * 和 fire() 的区别：
     *   fire = 目标方法被调用（不管开关）
     *   act  = 开关通过，真正要做事了
     * 两者分开，才能诊断"勾到了但被开关挡住"。
     */
    static void act(String key, String action) {
        Dm.log("ACT   " + key + " -> " + (action == null ? "执行" : action));
    }

    /** 勾到了但开关关着 —— 明确记录被拦，避免误判 hook 没挂上。 */
    static void skip(String key) {
        boolean log;
        synchronized (sFireLastLog) {
            long now = android.os.SystemClock.uptimeMillis();
            Long last = sFireLastLog.get("skip:" + key);
            log = last == null || now - last >= FIRE_LOG_GAP_MS;
            if (log) {
                sFireLastLog.put("skip:" + key, now);
            }
        }
        if (log) {
            Dm.log("SKIP  " + key + "（开关关闭，已放行原逻辑）");
        }
    }

    static int fireCount(String key) {
        synchronized (sFireCount) {
            Integer n = sFireCount.get(key);
            return n == null ? 0 : n;
        }
    }

    // ---------------------------------------------------------------- 延迟补装

    /** 等待补装的登记项 */
    private static final class Pending {
        final String key;
        final String clsName;
        final String label;
        final ClassLoader cl;
        final Runnable rebind;

        Pending(String key, String clsName, String label, ClassLoader cl, Runnable rebind) {
            this.key = key;
            this.clsName = clsName;
            this.label = label;
            this.cl = cl;
            this.rebind = rebind;
        }
    }

    private static final List<Pending> sPending = new ArrayList<>();
    private static volatile boolean sDoorbellInstalled = false;

    /**
     * 类还没加载好时登记补装，并挂一个 loadClass 门铃。
     *
     * 适用场景：目标 App 的 Compose 页面类、广告适配器类都是首次进入页面才加载，
     * 而模块的 handleLoadPackage 早于它们。2.8 的做法是当场 findClass，
     * 触发一次强制类加载——对加固/多 dex/Tinker 应用反而容易拿到错误的 Class；
     * 这里改成"等它自然加载，加载完再补 hook"。
     */
    static void retryWhenLoaded(String key, String clsName, String label,
                                ClassLoader cl, Runnable rebind) {
        synchronized (sPending) {
            for (Pending p : sPending) {
                if (p.key.equals(key) && p.clsName.equals(clsName)) {
                    return; // 已登记
                }
            }
            sPending.add(new Pending(key, clsName, label, cl, rebind));
        }
        Dm.log("WAIT  " + key + " <- " + label + " : 等 " + clsName + " 被加载后补装");
        installDoorbell(cl);
    }

    static int pendingCount() {
        synchronized (sPending) {
            return sPending.size();
        }
    }

    /**
     * 门铃：hook ClassLoader.loadClass。目标类一被加载就补装。
     *
     * 性能注意：loadClass 是全进程最热的调用之一。
     *   - 待办表空 → 第一行就 return，成本是一个 is-empty 判断；
     *   - 名字不匹配 → 一次字符串比较（先比长度再比内容）；
     *   - 全部装完 → 置 sDoorbellInstalled=true 但仍然保留 hook（Xposed 无法优雅卸载），
     *     靠第一个判断快速退出。
     */
    private static void installDoorbell(ClassLoader cl) {
        if (sDoorbellInstalled) {
            return;
        }
        synchronized (HookKit.class) {
            if (sDoorbellInstalled) {
                return;
            }
            try {
                XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        List<Pending> snapshot = null;
                        synchronized (sPending) {
                            if (sPending.isEmpty()) {
                                return;
                            }
                            String want = (String) param.args[0];
                            if (want == null) {
                                return;
                            }
                            for (int i = sPending.size() - 1; i >= 0; i--) {
                                Pending p = sPending.get(i);
                                if (p.clsName.equals(want)) {
                                    if (snapshot == null) {
                                        snapshot = new ArrayList<>();
                                    }
                                    snapshot.add(p);
                                    sPending.remove(i);
                                }
                            }
                        }
                        if (snapshot == null) {
                            return;
                        }
                        for (Pending p : snapshot) {
                            bind(p);
                        }
                    }
                });
                sDoorbellInstalled = true;
                Dm.log("doorbell installed (waiting classes will be rebound on loadClass)");
            } catch (Throwable t) {
                Dm.log("doorbell install failed: " + HookKit.desc(t));
            }
        }
    }

    private static void bind(Pending p) {
        try {
            // 补装必须等 App 自己把类加载完（此处已在 loadClass 之后），
            // 用 Class.forName(false) 直接取已加载的 Class 对象。
            Class<?> c = Class.forName(p.clsName, false, p.cl);
            if (c == null) {
                return;
            }
            Dm.log("REBIND " + p.key + " <- " + p.label + " (类已加载，补装中)");
            p.rebind.run();
        } catch (Throwable t) {
            Dm.log("REBIND 失败 " + p.key + " : " + HookKit.desc(t));
        }
    }

    // ---------------------------------------------------------------- 小工具

    /** 列出某个类里所有同名方法的签名，用于排查"名字对但签名变了" */
    static String signatures(Class<?> c, String name) {
        StringBuilder sb = new StringBuilder();
        try {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(name).append('(');
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(ps[i].getSimpleName());
                }
                sb.append("):").append(m.getReturnType().getSimpleName());
            }
        } catch (Throwable t) {
            return "?";
        }
        return sb.length() == 0 ? "(无同名方法)" : sb.toString();
    }

    /** 让某个类尽量被加载一次（只用于日志诊断，不用于 hook 决策） */
    static void probe(ClassLoader cl, String clsName) {
        try {
            Class.forName(clsName, false, cl);
            Dm.log("probe: 存在 " + clsName);
        } catch (Throwable t) {
            Dm.log("probe: 不存在 " + clsName + " (" + desc(t) + ")");
        }
    }

    /** 去重后的触发 key 集合（给报告用） */
    static Set<String> firedKeys() {
        synchronized (sFireCount) {
            return new LinkedHashSet<>(sFireCount.keySet());
        }
    }

    /** 兼容旧调用：直接拿类，失败返回 null 并上报 */
    static Class<?> findClass(String key, String label, ClassLoader cl, String clsName) {
        try {
            return XposedHelpers.findClass(clsName, cl);
        } catch (Throwable t) {
            classMissing(key, label, clsName, t);
            return null;
        }
    }
}
