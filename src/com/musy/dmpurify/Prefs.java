package com.musy.dmpurify;

/**
 * 配置读取口径。
 *
 * 历史包袱已清除：这里**不再**隐式检查 enabled 总开关。
 * 原实现让 getBool 受 enabled 约束，导致：
 *   - enabled 没有 UI 开关，默认 false → 界面净化/启动跳过/自动签到永远不生效；
 *   - 而 InstantReward 等走 Cfg.bool 不受约束 → 一半功能受管、一半不受，行为割裂。
 *
 * 现在语义统一：
 *   - enabled 只作为一个真实总开关，由 Init 在安装 hook 前判断一次（关掉则整套不装）；
 *   - 各功能开关彼此独立，读哪个就是哪个。
 */
final class Prefs {

    private Prefs() {
    }

    static boolean getBool(String key, boolean def) {
        return Cfg.getBool(key, def);
    }

    static long getLong(String key, long def) {
        return Cfg.getLong(key, def);
    }
}