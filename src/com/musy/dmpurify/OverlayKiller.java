package com.musy.dmpurify;

import android.app.Dialog;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.PopupWindow;
import android.widget.TextView;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 广告遮罩处理：把「加载视频 / 播放中」那类硬控遮罩收掉，换成我们自己的 Toast 提示。
 *
 * 为什么要它：
 *   秒发奖是在 showCustomAd 入口直接回调"已看完"，真实播放器没起来。
 *   应用/SDK 那层"广告加载中…"的遮罩本来是等播放回调来收的，一旦回调链和它
 *   期望的不完全对齐，遮罩就挂住不动 —— 表现就是"点看视频被硬控"。
 *   注意 WindMill 的 callLoadSuccess() 内部除了 adapterDidLoadAdSuccessAd
 *   还会调 adapterDidLoadAdReady，少这一下就可能卡住"已就绪"这一步。
 *
 * 判定规则（避免误伤正常弹窗）：
 *   1) 文本命中"结果类"关键词（成功/领取/获得/恭喜/奖励/失败/错误）  -> 放行
 *   2) 文本命中"加载类"关键词（加载/正在/缓冲/请稍候/播放中/稍等/广告）-> 收掉
 *   3) 文本读不出来（Compose 画的弹窗，遍历不到 TextView）
 *      且处于"刚秒发奖完的 8 秒窗口"内 -> 收掉
 *   4) 其它情况 -> 放行
 *
 * 开关：设置界面「收广告遮罩」(smooth)，默认开。
 */
final class OverlayKiller {

    /** 重复安装保护：同一进程里只挂一次，避免回调链重复执行。 */
    private static volatile boolean sInstalled = false;

    /** 刚秒发奖完的时间窗，用来兜 Compose 那种读不到文字的遮罩 */
    private static final long WINDOW_MS = 8000L;

    private static final String[] KEEP = {
            "成功", "领取", "获得", "恭喜", "奖励", "失败", "错误", "已发放",
    };
    private static final String[] LOAD = {
            "加载", "正在", "缓冲", "请稍候", "请稍等", "稍等", "播放中", "广告",
            "视频加载", "准备中", "请求中",
    };

    private static volatile long sLastRewardAt = 0L;
    private static volatile int sKilled = 0;
    private static volatile boolean sHinted = false;

    private OverlayKiller() {
    }

    /** InstantReward 走完那条链时调用，标记时间窗 */
    static void markReward() {
        sLastRewardAt = SystemClock.uptimeMillis();
    }

    static void install(ClassLoader cl) {
        // 无条件安装 hook，每次事件实时读 smooth 开关：
        // 开关开/关都不必重启 app（原实现关时直接不装，等于永久禁用）。
        Dm.log("overlay: installing hooks (smooth now=" + Cfg.bool("smooth", false)
                + ", 每次拦截前会重新判断)");

        try {
            XposedHelpers.findAndHookMethod(Dialog.class, "show", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                    HookKit.fire("overlay", "Dialog.show");
                        if (!Cfg.bool("smooth", false)) {
                                HookKit.skip("overlay");
                                return; // 开关实时判断：关掉后立刻不再拦截
                        }
                        Dialog d = (Dialog) param.thisObject;
                        String why = verdict(collectText(d));
                        if (why != null) {
                            param.setResult(null);
                            dismissQuietly(d);
                            report(why, d.getClass().getName());
                        }
                    } catch (Throwable t) {
                        Dm.log("overlay dialog error: " + t);
                    }
                }
            });
            HookKit.reg("overlay", "Dialog.show");
        } catch (Throwable t) {
            HookKit.fail("overlay", "Dialog.show", t);
        }

        try {
            XposedHelpers.findAndHookMethod(PopupWindow.class, "showAtLocation",
                    View.class, int.class, int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                        HookKit.fire("overlay", "PopupWindow.showAtLocation");
                                if (!Cfg.bool("smooth", false)) {
                                HookKit.skip("overlay");
                                return;
                                }
                                PopupWindow pw = (PopupWindow) param.thisObject;
                                String why = verdict(collectText(pw.getContentView()));
                                if (why != null) {
                                    param.setResult(null);
                                    pw.dismiss();
                                    report(why, "PopupWindow");
                                }
                            } catch (Throwable t) {
                                Dm.log("overlay popup error: " + t);
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(PopupWindow.class, "showAsDropDown",
                    View.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                        HookKit.fire("overlay", "PopupWindow.showAsDropDown");
                                if (!Cfg.bool("smooth", false)) {
                                HookKit.skip("overlay");
                                return;
                                }
                                PopupWindow pw = (PopupWindow) param.thisObject;
                                String why = verdict(collectText(pw.getContentView()));
                                if (why != null) {
                                    param.setResult(null);
                                    pw.dismiss();
                                    report(why, "PopupWindow.drop");
                                }
                            } catch (Throwable t) {
                                Dm.log("overlay popup drop error: " + t);
                            }
                        }
                    });
            HookKit.reg("overlay", "PopupWindow.show*");
        } catch (Throwable t) {
            HookKit.fail("overlay", "PopupWindow.show*", t);
        }

        // 应用自己的「广告加载中」loading toast（Compose 自绘，Dialog/PopupWindow 都抓不到）。
        // 源头：com.yy.myuko.shared.presentation.ad.AdLoadingToastKt.withAdLoadingToast
        //       调用 ToasterKt.loading(Toaster, "广告加载中", ToastConfig) 显示硬控。
        // 做法：让这条 loading toast 不显示；后续 dismiss 调用照常安全执行。
        hookLoadingToast(cl);
    }

    /** ToasterKt.loading / loading$default 签名（dex 实测）。
     *  loading(Toaster, String message, ToastConfig) : void
     *  loading$default(Toaster, String, ToastConfig, int flags, Object) : void */
    private static void hookLoadingToast(ClassLoader cl) {
        Class<?> toasterKt;
        Class<?> cfgCls;
        Class<?> toasterCls;
        try {
            toasterKt = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.widgets.toast.ToasterKt", cl);
            cfgCls = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.widgets.toast.ToastConfig", cl);
            toasterCls = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.widgets.toast.Toaster", cl);
        } catch (Throwable t) {
            Dm.log("overlay: toast classes missing: " + t);
            return;
        }

        // 两个重载各自独立 try：一个签名对不上不能拖累另一个
        try {
            XposedHelpers.findAndHookMethod(toasterKt, "loading",
                    toasterCls, String.class, cfgCls, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                        HookKit.fire("overlay", "ToasterKt.loading");
                                if (!Cfg.bool("smooth", false)) {
                                HookKit.skip("overlay");
                                return;
                                }
                                if (isAdLoadingText(param.args != null && param.args.length > 1
                                        ? param.args[1] : null)) {
                                    param.setResult(null);
                                    report("ad-loading-toast", "ToasterKt.loading");
                                }
                            } catch (Throwable t) {
                                Dm.log("overlay loading hook error: " + t);
                            }
                        }
                    });
            HookKit.reg("overlay", "ToasterKt.loading");
        } catch (Throwable t) {
            HookKit.fail("overlay", "ToasterKt.loading", t);
        }

        try {
            XposedHelpers.findAndHookMethod(toasterKt, "loading$default",
                    toasterCls, String.class, cfgCls, int.class, Object.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                        HookKit.fire("overlay", "ToasterKt.loading$default");
                                if (!Cfg.bool("smooth", false)) {
                                HookKit.skip("overlay");
                                return;
                                }
                                if (isAdLoadingText(param.args != null && param.args.length > 1
                                        ? param.args[1] : null)) {
                                    param.setResult(null);
                                    report("ad-loading-toast-default", "ToasterKt.loading$default");
                                }
                            } catch (Throwable t) {
                                Dm.log("overlay loading$default hook error: " + t);
                            }
                        }
                    });
            Dm.log("overlay: hooked ToasterKt.loading$default");
        } catch (Throwable t) {
            Dm.log("overlay: hook ToasterKt.loading$default failed: " + t);
        }
    }

    /** 判定是不是「广告加载中」那条 loading 文案（避免误伤其它正常 loading）。
     *  只命中含「广告」且含「加载/加载中」的文案。 */
    private static boolean isAdLoadingText(Object msg) {
        if (!(msg instanceof CharSequence)) {
            return false;
        }
        String s = msg.toString();
        return s.contains("广告") && (s.contains("加载") || s.contains("正在"));
    }

    // ---------------------------------------------------------------- 判定

    private static String verdict(String text) {
        String flat = text == null ? "" : text.replace('\n', ' ').trim();
        if (flat.length() > 0 && containsAny(flat, KEEP)) {
            return null;
        }
        if (containsAny(flat, LOAD)) {
            return "load-text:" + abbreviate(flat);
        }
        if (flat.length() == 0 && inRewardWindow()) {
            return "opaque-in-window";
        }
        return null;
    }

    private static boolean inRewardWindow() {
        long t = sLastRewardAt;
        return t > 0L && SystemClock.uptimeMillis() - t <= WINDOW_MS;
    }

    private static boolean containsAny(String s, String[] keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- 取文本

    private static String collectText(Dialog d) {
        StringBuilder sb = new StringBuilder();
        try {
            View msg = d.findViewById(android.R.id.message);
            if (msg != null) {
                walk(msg, sb, 0);
            }
        } catch (Throwable ignored) {
        }
        try {
            View root = d.getWindow() != null ? d.getWindow().getDecorView() : null;
            if (root != null) {
                walk(root, sb, 0);
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static String collectText(View root) {
        StringBuilder sb = new StringBuilder();
        walk(root, sb, 0);
        return sb.toString();
    }

    private static void walk(View v, StringBuilder sb, int depth) {
        if (v == null || depth > 60) {
            return;
        }
        if (v instanceof TextView) {
            try {
                CharSequence cs = ((TextView) v).getText();
                if (cs != null && cs.length() > 0) {
                    sb.append(cs).append('\n');
                }
            } catch (Throwable ignored) {
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            int n = g.getChildCount();
            for (int i = 0; i < n; i++) {
                walk(g.getChildAt(i), sb, depth + 1);
            }
        }
    }

    // ---------------------------------------------------------------- 收尾

    private static void report(String why, String who) {
        sKilled++;
        Dm.log("overlay KILLED #" + sKilled + " (" + why + ") " + who);
        // 提示已收口到 ToastHub，这里不再弹"已跳过广告加载/已跳过视频播放"
        // —— 一进 App 会连弹好几条，纯噪音。只记日志。
        if (!sHinted) {
            sHinted = true;
            Dm.log("overlay: 首次拦截 (" + why + ")");
        }
    }

    private static void dismissQuietly(Dialog d) {
        try {
            d.dismiss();
        } catch (Throwable ignored) {
        }
    }

    private static String abbreviate(String s) {
        return s.length() > 60 ? s.substring(0, 60) + "…" : s;
    }
}