package com.musy.dmpurify;

import android.app.Activity;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 秒发奖：激励/插屏视频不播放，直接走完"已观看并应发奖"回调链。
 *
 * 为什么要覆盖两类适配器：
 *   风车是聚合层，同一个"看视频领奖励"位置，服务端策略不同会解析到不同适配器。
 *   激励走 WMCustomRewardAdapter，**插屏走 WMCustomInterstitialAdapter** ——
 *   后者同样带 callVideoAdReward / callVideoAdPlayComplete / callVideoAdClosed，
 *   应用接回调的方式一致。只挂激励就会出现"有时候广告跳不过"。
 *   （无双那版把五类适配器全改成 native，也是同一原因。）
 *
 * 回调链（与真实播放一致）：
 *   adapterDidLoadAdSuccessAd(adapter, strategy)
 *   adapterDidStartPlayingAd (adapter, strategy, null)
 *   adapterDidPlayEndAd      (adapter, strategy)
 *   adapterDidRewardAd       (adapter, strategy, true)   ← 关键：直接给"已发奖"
 *   adapterDidCloseAd        (adapter, strategy)
 *
 * 兜底策略：不管回调链成功与否，都 setResult(null) —— 绝不让真广告播出来；
 *   链子失败只记日志 + 提示，剩下的遮罩交给 OverlayKiller 收。
 *
 * 另外对开屏/横幅/原生三类适配器只挂"记录"，不改行为，
 *   这样日志能告诉我们漏网的广告到底走的是哪条路。
 *
 * 注意：改的是客户端"观看完成"判定，不伪造上报给服务端的观看时长数据。
 */
final class InstantReward {

    /** 重复安装保护：同一进程里只挂一次，避免回调链重复执行。 */
    private static volatile boolean sInstalled = false;

    private static final String BASE = "com.windmill.sdk.custom.WMAdBaseAdapter";
    private static final String STRATEGY = "com.windmill.sdk.strategy.a";
    private static final String CONNECTOR = "com.windmill.sdk.base.WMAdConnector";

    /** 走"视频 + 发奖"这条链的适配器 */
    private static final String REWARD_ADAPTER =
            "com.windmill.sdk.custom.WMCustomRewardAdapter";
    private static final String INTERSTITIAL_ADAPTER =
            "com.windmill.sdk.custom.WMCustomInterstitialAdapter";

    /** 只记录、不改行为的适配器（用来定位漏网广告） */
    private static final String[] LOG_ONLY = {
            "com.windmill.sdk.custom.WMCustomSplashAdapter",
            "com.windmill.sdk.custom.WMCustomBannerAdapter",
            "com.windmill.sdk.custom.WMCustomNativeAdapter",
    };

    private static volatile boolean sFailToasted = false;
    private static volatile int sCount = 0;

    private InstantReward() {
    }

    static void install(ClassLoader cl) {
        // 无条件安装 hook，每次展示前实时读开关：
        // 原实现在开关关闭时直接不安装，等于永久禁用（开了也得重启才生效）。
        if (!Cfg.bool("reward", false) && !Cfg.bool("interstitial", false)) {
            Dm.log("instant-reward: both off now, hooks installed and re-checked per ad");
        }
        try {
            final Class<?> base = XposedHelpers.findClass(BASE, cl);
            final Class<?> conn = XposedHelpers.findClass(CONNECTOR, cl);
            // strategy 类不硬编码全名：从 base 里"值为 strategy 类型的字段"反推，
            // SDK 换包名/换混淆名也能跟上。拿不到再退回旧全名。
            final Class<?> strat = findStrategyClass(base, cl);

            // 旧版硬编码 getDeclaredMethod("a") / getDeclaredField("a")，SDK 一升级
            // 混淆名变化就整条链失效且 selfCheck 查不出来。改为按签名定位：
            // connector 方法 = 无参且返回 WMAdConnector；strategy 字段 = 类型为 strategy.a。
            // 拿不到时保留旧混淆名兜底，双保险。
            final Method getConnector = findConnectorMethod(base, conn);
            if (getConnector == null) {
                throw new NoSuchMethodException("connector method (by return type)");
            }
            getConnector.setAccessible(true);
            final Field strategyField = findStrategyField(base, strat);
            if (strategyField == null) {
                throw new NoSuchFieldException("strategy field (by type)");
            }
            strategyField.setAccessible(true);

            final Method loadOk = conn.getMethod("adapterDidLoadAdSuccessAd", base, strat);
            final Method start = conn.getMethod("adapterDidStartPlayingAd",
                    base, strat, Map.class);
            final Method end = conn.getMethod("adapterDidPlayEndAd", base, strat);
            final Method reward = conn.getMethod("adapterDidRewardAd",
                    base, strat, boolean.class);
            final Method close = conn.getMethod("adapterDidCloseAd", base, strat);

            hookVideoAdapter(cl, strat, REWARD_ADAPTER, "reward",
                    getConnector, strategyField, loadOk, start, end, reward, close);
            hookVideoAdapter(cl, strat, INTERSTITIAL_ADAPTER, "interstitial",
                    getConnector, strategyField, loadOk, start, end, reward, close);

            for (String cls : LOG_ONLY) {
                hookLogOnly(cl, strat, cls);
            }
        } catch (Throwable t) {
            // 2.8 这里只写了条日志，外层 Init.run 却记 OK ——
            // 秒发奖其实一次都没装上，状态页还是绿的。必须上报。
            HookKit.fail("reward", "windmill 适配器反射", t);
            HookKit.fail("interstitial", "windmill 适配器反射", t);
        }
    }

    /** 视频类适配器：走完整发奖链 + 兜底不让广告播 */
    private static void hookVideoAdapter(final ClassLoader cl, final Class<?> strat,
                                         final String cls, final String cfgKey,
                                         final Method getConnector,
                                         final Field strategyField, final Method loadOk,
                                         final Method start, final Method end,
                                         final Method reward, final Method close) {
        try {
            XposedHelpers.findAndHookMethod(cls, cl, "showCustomAd",
                    Activity.class, ViewGroup.class, strat,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.thisObject == null) {
                                return;
                            }
                            // 打点必须在开关判断之前：
                            // 这样"开关关着"和"hook 没挂上"才区分得开
                            HookKit.fire(cfgKey, "showCustomAd");
                            if (!Cfg.bool(cfgKey, false)) {
                                HookKit.skip(cfgKey);
                                return; // 用自己的开关：插屏看 interstitial，激励看 reward
                            }
                            HookKit.act(cfgKey, "拦截广告并派发奖励回调");
                            // 同一广告位 1.5s 内只派发一次回调链。
                            // 2.8 定义了 tooSoon() 却从没调用过，等于没有冷却。
                            final boolean cooled = tooSoon(cls);
                            boolean paid = false;
                            try {
                                Object adapter = param.thisObject;
                                Object connector = getConnector.invoke(adapter);
                                Object strategy = strategyField.get(adapter);
                                if (cooled) {
                                    Dm.log("reward: 冷却中，跳过重复派发 (" + shortName(cls) + ")");
                                } else if (connector != null && strategy != null) {
                                    loadOk.invoke(connector, adapter, strategy);
                                    start.invoke(connector, adapter, strategy, null);
                                    end.invoke(connector, adapter, strategy);
                                    reward.invoke(connector, adapter, strategy, Boolean.TRUE);
                                    close.invoke(connector, adapter, strategy);
                                    paid = true;
                                } else {
                                    Dm.log("reward: connector/strategy null on "
                                            + adapter.getClass().getSimpleName()
                                            + " (ad suppressed anyway, no reward fired)");
                                }
                            } catch (Throwable t) {
                                Dm.log("reward chain failed on " + cls + ": " + t);
                                if (!sFailToasted) {
                                    sFailToasted = true;
                                    ToastHub.rewardFailed();
                                }
                            }
                            // 兜底：无论链子成不成，都不让真广告播出来
                            param.setResult(null);
                            OverlayKiller.markReward();
                            if (paid) {
                                sCount++;
                                Dm.log("reward: 秒发奖已触发 #" + sCount
                                        + " via " + shortName(cls)
                                        + "（客户端伪造播放完成并发放奖励，非服务端确认）");
                                ToastHub.rewardGranted();
                            } else {
                                Dm.log("reward: ad suppressed without reward (" + shortName(cls) + ")");
                            }
                        }
                    });
            Dm.log("instant-reward hooked: " + shortName(cls) + ".showCustomAd");
            HookKit.reg(cls.contains("Interstitial") ? "interstitial" : "reward",
                    shortName(cls) + ".showCustomAd");
        } catch (Throwable t) {
            HookKit.fail(cls.contains("Interstitial") ? "interstitial" : "reward",
                    shortName(cls) + ".showCustomAd", t);
        }
    }

    /** 同一适配器 1.5s 冷却，防止同一广告位重复派发（多线程回调，必须并发安全） */
    private static final java.util.concurrent.ConcurrentHashMap<String, Long> sLastFire =
            new java.util.concurrent.ConcurrentHashMap<String, Long>();

    private static boolean tooSoon(String cls) {
        long now = android.os.SystemClock.uptimeMillis();
        Long last = sLastFire.get(cls);
        if (last != null && now - last < 1500L) {
            return true;
        }
        sLastFire.put(cls, now);
        return false;
    }

    /** 其它类适配器：只记录谁在展示，不动行为 */
    private static void hookLogOnly(final ClassLoader cl, final Class<?> strat,
                                    final String cls) {
        try {
            XposedHelpers.findAndHookMethod(cls, cl, "showCustomAd",
                    Activity.class, ViewGroup.class, strat,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                HookKit.fire("adProbe", param.thisObject.getClass().getSimpleName());
                                Dm.log("ad shown (not suppressed): "
                                        + param.thisObject.getClass().getSimpleName());
                            } catch (Throwable ignored) {
                            }
                        }
                    });
            Dm.log("ad probe hooked: " + shortName(cls) + ".showCustomAd (log only)");
        } catch (Throwable t) {
            Dm.log("ad probe hook failed for " + shortName(cls) + ": " + t);
        }
    }

    /** 从 base 的字段类型反推 strategy 类（包名含 windmill.sdk.strategy），拿不到退回旧全名。 */
    private static Class<?> findStrategyClass(Class<?> base, ClassLoader cl) {
        for (Field f : base.getDeclaredFields()) {
            Class<?> t = f.getType();
            String n = t.getName();
            if (n != null && n.contains("windmill.sdk.strategy")) {
                return t;
            }
        }
        try {
            return XposedHelpers.findClass(STRATEGY, cl);  // 兜底
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按"无参 + 返回 WMAdConnector"定位取 connector 的方法，找不到退回旧混淆名 a()。 */
    private static Method findConnectorMethod(Class<?> base, Class<?> connectorCls) {
        Method found = null;
        for (Method m : base.getDeclaredMethods()) {
            if (m.getParameterTypes().length == 0
                    && (m.getReturnType() == connectorCls
                        || connectorCls.isAssignableFrom(m.getReturnType()))) {
                if (found != null) {
                    // getDeclaredMethods() 顺序不保证；多个候选时优先旧名 a() 避免取错。
                    Dm.log("reward: multiple connector getters: "
                            + found.getName() + " / " + m.getName());
                    if ("a".equals(m.getName())) return m;
                    continue;
                }
                found = m;
            }
        }
        if (found != null) return found;
        try {
            return base.getDeclaredMethod("a");  // 兜底
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按"字段类型 == strategy"定位 strategy 字段，找不到退回旧混淆名 a。 */
    private static Field findStrategyField(Class<?> base, Class<?> stratCls) {
        for (Field f : base.getDeclaredFields()) {
            if (f.getType() == stratCls) {
                return f;
            }
        }
        try {
            return base.getDeclaredField("a");  // 兜底
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String shortName(String cls) {
        int i = cls.lastIndexOf('.');
        return i < 0 ? cls : cls.substring(i + 1);
    }


}