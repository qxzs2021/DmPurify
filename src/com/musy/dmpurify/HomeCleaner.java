package com.musy.dmpurify;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 界面净化：全部在 Composable **渲染层**拦截，不动状态机。
 *
 * 依据 动漫共和国 1.0.11 静态分析（smali 逐条核对过签名）：
 *
 *  ContinueWatchingFloatingCard  HomePageKt  private static final (…,Composer,II)V
 *  VipRedeemCell                 VipRedeemCellKt  public static final (…,Composer,I)V
 *  HomeVipRow                    HomeVipRowComponentKt  public static final (ComponentSpace,String,Function1)V
 *  TaskMemberGuideBanner         WelfareContentKt  private static final (String,Function0,Composer,I)V
 *  VipPromoCard                  MePageKt  private static final (Function0,Composer,I)V
 *  NewVipBanner                  VipBannerKt  public static final (…,Composer,II)V
 *  VipMemberCard                 VipMemberCardKt  public static final (…,Composer,II)V
 *
 * 统一做法：在方法入口 setResult(null)，让 @Composable 函数体完全不执行。
 * 组（group）是在函数体内 startRestartGroup 才开启的，跳过整个函数体
 * 不会产生不配对的 group，Compose 运行时是安全的。
 *
 * 2.9 修复：2.8 的 hideComposable 把 ClassNotFound / 找不到方法都 catch 成
 * 一条 Dm.log，然后外层 Init.run 照样记 OK —— 于是"7 个净化全部注册成功，
 * 一个都不触发"。现在每一项都必须上报 REG / MISS / FIRE。
 */
final class HomeCleaner {

    /** 重复安装保护。 */
    private static volatile boolean sInstalled = false;

    /** 已挂上的项数 / 项数，用来给状态页一个"6/7"的实数 */
    private static int sOk = 0;
    private static int sTotal = 0;

    private HomeCleaner() {
    }

    static void install(ClassLoader cl) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        sOk = 0;
        sTotal = 0;

        // 所有净化项一律无条件安装 hook，但渲染期实时读开关：
        // 改开关不需要重启 app，立刻响应，且能随时改回来。
        hideComposable(cl, Targets.HOME_PAGE_KT, "ContinueWatchingFloatingCard",
                "hideContinueWatching", "继续观看浮窗");
        hideComposable(cl, Targets.VIP_REDEEM_KT, "VipRedeemCell",
                "hideVipRedeem", "免费兑换");
        hideVipRowRender(cl);
        hideWelfarePromo(cl);
        hideComposable(cl, "com.yy.myuko.shared.presentation.screen.main.me.MePageKt",
                "VipPromoCard", "hideMePromo", "我的页会员推广横幅");
        hideComposable(cl, "com.yy.myuko.shared.presentation.screen.episode.widget.VipBannerKt",
                "NewVipBanner", "hideEpisodePromo", "播放页「观看视频免费领取VIP」横幅");
        hideComposable(cl, "com.yy.myuko.shared.presentation.screen.episode.widget.VipMemberCardKt",
                "VipMemberCard", "hideEpisodePromo", "播放页「广告太烦？兑换会员」横幅");

        if (sOk == sTotal && sTotal > 0) {
            HookKit.reg("clean", sOk + "/" + sTotal + " 项已挂");
        } else {
            // 失败原因已经由各项自己 noteFail 覆盖进去了，这里补一条汇总
            HookKit.miss("clean", "界面净化汇总", "仅 " + sOk + "/" + sTotal + " 项挂上");
        }
        Dm.log("clean: " + sOk + "/" + sTotal + " 项净化 hook 已挂");
    }

    /** 任务中心里的推广位：升级会员横幅 */
    private static void hideWelfarePromo(final ClassLoader cl) {
        sTotal++;
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.yy.myuko.shared.presentation.screen.welfare.WelfareContentKt", cl);
            boolean found = false;
            for (final Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals("TaskMemberGuideBanner")) {
                    continue;
                }
                if (m.getReturnType() != void.class) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        // 第一行打点，先于任何开关判断：
                        // 这样"开关关了所以没动手"和"hook 没挂上"能分清
                        HookKit.fire("hideWelfarePromo", "TaskMemberGuideBanner");
                        if (!Prefs.getBool("hideWelfarePromo", false)) {
                            return; // 开关关了 → 放行（能改回来）
                        }
                        param.setResult(null);
                    }
                });
                found = true;
            }
            if (found) {
                sOk++;
                HookKit.reg("hideWelfarePromo", "任务中心升级会员横幅");
            } else {
                HookKit.miss("hideWelfarePromo", "TaskMemberGuideBanner",
                        "方法名对不上，实际签名: " + HookKit.signatures(cls, "TaskMemberGuideBanner"));
            }
        } catch (Throwable t) {
            HookKit.fail("hideWelfarePromo", "WelfareContentKt", t);
        }
    }

    /** 拦截某个无返回值(渲染)的 @Composable 方法，渲染期实时读开关 */
    private static void hideComposable(final ClassLoader cl, final String className,
                                       final String methodName,
                                       final String cfgKey, final String label) {
        sTotal++;
        try {
            Class<?> cls = XposedHelpers.findClass(className, cl);
            int hooked = 0;
            for (final Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals(methodName)) {
                    continue;
                }
                if (m.getReturnType() != void.class) {
                    continue; // 跳过 lambda / access 辅助方法
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        HookKit.fire(cfgKey, label);
                        if (!Prefs.getBool(cfgKey, false)) {
                            HookKit.skip(cfgKey);
                            return; // 开关关了 → 放行（能改回来）
                        }
                        HookKit.act(cfgKey, "隐藏该组件");
                        param.setResult(null);
                    }
                });
                hooked++;
            }
            if (hooked > 0) {
                sOk++;
                HookKit.reg(cfgKey, label + " x" + hooked);
            } else {
                HookKit.miss(cfgKey, label,
                        "类在但方法对不上，实际: " + HookKit.signatures(cls, methodName));
            }
        } catch (Throwable t) {
            HookKit.fail(cfgKey, label, t);
            // 类还没被加载 → 登记补装（Compose 页面类通常是首次进页面才加载）
            HookKit.retryWhenLoaded(cfgKey, className, label, cl, new Runnable() {
                public void run() {
                    hideComposable(cl, className, methodName, cfgKey, label);
                }
            });
        }
    }

    /** HomeVipRow 渲染重载：首参是 ComponentSpace、返回 void */
    private static void hideVipRowRender(final ClassLoader cl) {
        sTotal++;
        try {
            Class<?> cls = XposedHelpers.findClass(Targets.VIP_ROW_COMPONENT_KT, cl);
            Class<?> spaceCls = XposedHelpers.findClass(Targets.COMPONENT_SPACE, cl);
            boolean found = false;
            for (final Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals("HomeVipRow")) {
                    continue;
                }
                if (m.getReturnType() != void.class) {
                    continue;
                }
                Class<?>[] pts = m.getParameterTypes();
                if (pts.length < 1 || !spaceCls.isAssignableFrom(pts[0])) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        HookKit.fire("hideVipBanner", "HomeVipRow(渲染)");
                        if (!Prefs.getBool("hideVipBanner", false)) {
                            return; // 开关关了 → 放行（能改回来）
                        }
                        param.setResult(null);
                    }
                });
                found = true;
            }
            if (found) {
                sOk++;
                HookKit.reg("hideVipBanner", "SVIP 尊享横幅");
            } else {
                HookKit.miss("hideVipBanner", "HomeVipRow",
                        "没有首参 ComponentSpace 且返回 void 的重载: "
                                + HookKit.signatures(cls, "HomeVipRow"));
            }
        } catch (Throwable t) {
            HookKit.fail("hideVipBanner", "HomeVipRowComponentKt", t);
        }
    }
}
