package com.musy.dmpurify;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * hook 状态登记：区分「注册」「触发」「没装上」三种，并记录失败原因。
 *
 * 2.8 只有 boolean（挂上/没挂上），而且挂不上的判断还不准，导致：
 *   - 内部 catch 吞掉异常 → 外层当成功 → 状态页全绿
 *   - 七个模块从来没调过 markEntered → 状态页永远「尚未触发」
 * 两个假象叠在一起，就成了「全部注册成功但全程不触发」。
 *
 * 现在：
 *   note(key,true)      → 注册成功
 *   noteFail(key,why)   → 没装上，带原因
 *   markEntered(key)    → 真的被调用过（由 HookKit.fire 驱动）
 */
public final class HookStatus {

    /** hook 名 -> 是否注册成功 */
    private static final Map<String, Boolean> sHooks = new LinkedHashMap<String, Boolean>();
    /** hook 名 -> 失败原因（仅注册失败时存在） */
    private static final Map<String, String> sFailReason = new LinkedHashMap<String, String>();
    /** 附加事实（签到状态 / 阶梯进度） */
    private static final Map<String, String> sFacts = new LinkedHashMap<String, String>();
    /** 已实际触发过的 hook（区别于"已注册"） */
    private static final java.util.Set<String> sEntered =
            java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<String, Boolean>());

    private HookStatus() {
    }

    public static void note(String name, boolean ok) {
        if (ok) {
            synchronized (sHooks) {
                sHooks.put(name, true);
                sFailReason.remove(name);
            }
            Dm.log("hook status: " + name + " = OK (registered)");
        } else {
            noteFail(name, "unknown");
        }
    }

    /** 注册失败：记录原因，不再当作 OK。 */
    public static void noteFail(String name, String why) {
        synchronized (sHooks) {
            sHooks.put(name, false);
            sFailReason.put(name, why == null ? "unknown" : why);
        }
        Dm.log("hook status: " + name + " = FAIL (" + (why == null ? "unknown" : why) + ")");
    }

    public static void fact(String key, String value) {
        synchronized (sFacts) {
            sFacts.put(key, value);
        }
    }

    /** hook 实际触发时调用（区别于注册成功）。 */
    public static void markEntered(String name) {
        boolean first;
        synchronized (sEntered) {
            first = sEntered.add(name);
        }
        if (first) {
            Dm.log("hook entered: " + name);
        }
    }

    /** 已触发集合快照。 */
    public static java.util.Set<String> entered() {
        synchronized (sEntered) {
            return new java.util.LinkedHashSet<String>(sEntered);
        }
    }

    /** 当前 hook 注册快照（给跨进程状态报告用）。 */
    public static java.util.LinkedHashMap<String, Boolean> snapshot() {
        synchronized (sHooks) {
            return new java.util.LinkedHashMap<String, Boolean>(sHooks);
        }
    }

    /** 失败原因快照。 */
    public static java.util.LinkedHashMap<String, String> failSnapshot() {
        synchronized (sHooks) {
            return new java.util.LinkedHashMap<String, String>(sFailReason);
        }
    }

    /** 附加事实快照。 */
    public static java.util.LinkedHashMap<String, String> facts() {
        synchronized (sFacts) {
            return new java.util.LinkedHashMap<String, String>(sFacts);
        }
    }

    /**
     * 把当前状态推给跨进程报告（设置界面读）。写盘自带 300ms 节流。
     * 首次注册、首次触发、登录态变化都调它，界面才能看到实时结果。
     */
    public static void publish() {
        try {
            com.musy.dmpurify.core.HookReport.writeState(
                    Ver.NAME, snapshot(), failSnapshot(), entered());
        } catch (Throwable t) {
            Dm.log("hook status publish failed: " + HookKit.desc(t));
        }
    }
}
