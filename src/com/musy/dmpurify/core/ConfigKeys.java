package com.musy.dmpurify.core;

/**
 * 配置键定义 —— 所有开关的**唯一权威清单**。
 *
 * 加新功能时只改这里，UI 与 hook 都会自动跟上。
 * 顺序即 UI 显示顺序。
 */
public final class ConfigKeys {

    /** 当前全部开关。 */
    public static final String[] ALL = {
            // 广告
            "reward",               // 秒发奖
            "interstitial",         // 插屏秒发奖
            "smooth",               // 干掉广告遮罩
            // 检测
            "guard",                // 关加固检测
            // 净化
            "splashEnabled",        // 跳过启动页
            "skipFirstLaunch",      // 首次启动也跳过
            "hideContinueWatching", // 隐藏继续观看
            "hideVipRedeem",        // 隐藏免费兑换
            "hideVipBanner",        // 隐藏 SVIP 横幅
            "hideTaskTab",          // 去掉任务 Tab
            "hideWelfarePromo",     // 隐藏任务页会员推广
            "hideMePromo",          // 隐藏我的页推广
            "hideEpisodePromo",     // 隐藏播放页会员横幅
            // 任务
            "autoSignIn",           // 自动签到
            "autoWatch",            // 自动看视频
            // 其他
            "blockTinker",          // 阻止热更新补丁（必须开，否则 hook 随时失效）
            "blockUpdate",          // 不检查更新
            "toast",                // 生效提示
    };

    /** 历史键：文件里出现时接受但不写回，避免旧配置被判"不完整"。 */
    public static final String[] LEGACY = {
            "enabled", "autoWelfare", "autoClaimWatch", "allowRoot", "fakeVip",
            "autoCleanTinker",
    };

    /** 扩展键：非开关（数值/字符串），允许保留。 */
    public static final String[] EXTRA = {
            "watchFactor", "delayMs", "autoClaim", "testGuard",
    };

    private ConfigKeys() {
    }

    /** 该键是否允许保留在文件里。 */
    public static boolean isKnown(String k) {
        return contains(ALL, k) || contains(LEGACY, k) || contains(EXTRA, k);
    }

    /** 该键是否是真正的开关（写 UI 用）。 */
    public static boolean isSwitch(String k) {
        return contains(ALL, k);
    }

    /** 默认值：功能保持关闭；热更新保护与界面默认值保持一致。 */
    public static String defaultOf(String key) {
        return "blockTinker".equals(key) ? "true" : "false";
    }

    private static boolean contains(String[] arr, String k) {
        if (k == null) {
            return false;
        }
        for (String a : arr) {
            if (a.equals(k)) {
                return true;
            }
        }
        return false;
    }
}
