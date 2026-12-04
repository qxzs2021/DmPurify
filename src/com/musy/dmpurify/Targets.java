package com.musy.dmpurify;

/**
 * 任务中心相关的类名常量集中在这里，避免散落在各 hook 里。
 * 全部来自 动漫共和国 1.0.11 静态分析（见 README）。
 */
final class Targets {

    private Targets() {
    }

    // ---- 福利页（任务中心）----
    static final String WELFARE_SCREEN_KT =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareScreenKt";
    static final String WELFARE_VIEW_MODEL =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareViewModel";
    static final String WELFARE_STATE =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareState";
    static final String WELFARE_ACTION =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareAction";
    /** 点击"签到"时 UI 派发的动作 */
    static final String ACTION_SIGN_IN =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareAction$SignIn";
    /** 点击"去完成/领取"时 UI 派发的动作，含 WelfareTask 字段 */
    static final String ACTION_COMPLETE_TASK =
            "com.yy.myuko.shared.presentation.screen.welfare.WelfareAction$CompleteTask";

    // ---- 首页任务入口（底部「任务」Tab 的路由）----
    static final String MAIN_ACTIVITY =
            "com.yy.myuko.app.MainActivityTinker";

    // ---- 首页净化 ----
    static final String HOME_PAGE_KT =
            "com.yy.myuko.shared.presentation.screen.main.home.HomePageKt";
    static final String VIP_REDEEM_KT =
            "com.yy.myuko.shared.presentation.screen.main.home.component.vip.VipRedeemCellKt";
    static final String VIP_ROW_COMPONENT_KT =
            "com.yy.myuko.shared.presentation.screen.main.home.component.vip.HomeVipRowComponentKt";
    static final String COMPONENT_SPACE =
            "com.yy.myuko.feature.dynamiclayout.composer.ComponentSpace";

    // ---- 启动页 ----
    static final String SPLASH_VM =
            "com.yy.myuko.shared.presentation.screen.splash.SplashViewModel";
    static final String SPLASH_ACTION_ENTER =
            "com.yy.myuko.shared.presentation.screen.splash.SplashAction$Enter";
    static final String SPLASH_STATE_FINISHED =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Finished";
    static final String SPLASH_STATE_BRAND =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Showing$Brand";
    static final String SPLASH_STATE_AD =
            "com.yy.myuko.shared.presentation.screen.splash.SplashState$Showing$Ad";

    // ---- 任务类型枚举 ----
    static final String TASK_TYPE =
            "com.yy.myuko.shared.domain.welfare.model.TaskType";
}
