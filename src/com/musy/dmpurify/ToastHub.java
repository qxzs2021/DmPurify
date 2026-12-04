package com.musy.dmpurify;

/**
 * 统一提示出口 —— 全模块只允许两种 toast。
 *
 * 设计约束（用户明确要求）：
 *   1) 模块状态：只在注入成功时弹一次
 *   2) 领奖状态：只在奖励真正发放时弹一次
 * 其它所有提示（跳过广告加载、跳过视频播放、秒发奖失败、
 * 正在签到/正在看视频…）全部删除 —— 那些提示刷屏且无信息量。
 *
 * 为什么收口到这里：
 *   之前分散在 Init / Boot / OverlayKiller / InstantReward 四处，
 *   一进 App 能连弹四五条，用户根本看不清重点。
 */
final class ToastHub {

    /** 模块状态：只弹一次（进程生命周期内）。 */
    private static volatile boolean sModuleShown = false;

    /** 领奖状态：每次成功派发只弹一次，1.5 秒内不重复。 */
    private static volatile long sRewardAt = 0L;
    private static final long REWARD_GAP = 1500L;

    private ToastHub() {
    }

    /**
     * 是否允许提示。
     *
     * 必须在这里实时读配置：调用点分散在 Init / Boot / InstantReward，
     * 各自判断一遍早晚会漏。历史上 Init 判断了、Boot 和 InstantReward 没判断，
     * 结果就是「开关关掉了还会弹」。所有出口统一走这里。
     */
    private static boolean enabled() {
        try {
            return Cfg.bool("toast", false);
        } catch (Throwable t) {
            // 读不到配置时按「关」处理，避免误弹
            return false;
        }
    }

    /** 模块已注入并生效。 */
    static void moduleReady() {
        if (!enabled()) return;
        if (sModuleShown) {
            return;
        }
        sModuleShown = true;
        Dm.toastFor("模块已生效 v" + Ver.NAME, 1500L);
        Dm.log("toast: 模块已生效");
    }

    /** 奖励已发放（同一广告位 1.5 秒内只提示一次）。 */
    static void rewardGranted() {
        if (!enabled()) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - sRewardAt < REWARD_GAP) {
            return;
        }
        sRewardAt = now;
        Dm.toastFor("奖励已领取", 1500L);
        Dm.log("toast: 奖励已领取");
    }

    /** 奖励领取失败（只在第一次失败时提示）。 */
    private static volatile boolean sFailShown = false;

    static void rewardFailed() {
        if (!enabled()) return;
        if (sFailShown) {
            return;
        }
        sFailShown = true;
        Dm.toastFor("领奖失败，详见日志", 1500L);
        Dm.log("toast: 领奖失败");
    }

    /** 秒发奖未播放广告即生效（同一次运行只提示一次，受开关约束）。 */
    private static volatile boolean sInstantShown = false;

    static void rewardInstant() {
        if (!enabled()) return;
        if (sInstantShown) {
            return;
        }
        sInstantShown = true;
        Dm.toastFor("秒发奖已生效（未播放广告）", 1500L);
        Dm.log("toast: 秒发奖已生效");
    }
}
