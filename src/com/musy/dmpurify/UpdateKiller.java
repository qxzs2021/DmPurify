package com.musy.dmpurify;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 去除更新：让版本检查永远返回"已是最新"。
 *
 * 依据 1.0.11 静态分析：
 *   com.yy.myuko.business.hotplug.core.BaseApkUpgradeCoordinator
 *     .checkBaseUpgrade(Continuation) : Object
 *       内部经 HotplugRunMutex 发起版本检查请求，返回
 *       arrow.core.Either<UpdateCheckError, BaseUpdateResult>
 *       其中 BaseUpdateResult 有两个实现：
 *         BaseUpdateResult.UpToDate          ← 已是最新（单例 INSTANCE）
 *         BaseUpdateResult.UpdateAvailable   ← 有新版本
 *
 * 直接返回 Either.Right(UpToDate.INSTANCE)：
 *   - 不发版本检查请求
 *   - 业务层判定"已是最新"，不弹更新对话框
 *
 * 注意：这是协程方法，返回值是 Object（可能是 COROUTINE_SUSPENDED 或结果本身），
 * 同步返回 Either 是合法的——调用方会直接拿到这个值继续。
 */
final class UpdateKiller {

    /** 重复安装保护。 */
    private static volatile boolean sInstalled = false;

    private static final String TAG = "";

    private static final String CLS_COORDINATOR =
            "com.yy.myuko.business.hotplug.core.BaseApkUpgradeCoordinator";
    private static final String CLS_UP_TO_DATE =
            "com.yy.myuko.business.hotplug.model.BaseUpdateResult$UpToDate";
    private static final String CLS_EITHER_RIGHT = "arrow.core.Either$Right";

    private UpdateKiller() {
    }

    static void install(ClassLoader cl) {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        // 无条件安装，调用时实时读 blockUpdate
        try {
            final Class<?> coordinator = XposedHelpers.findClass(CLS_COORDINATOR, cl);
            final Object upToDate = XposedHelpers.getStaticObjectField(
                    XposedHelpers.findClass(CLS_UP_TO_DATE, cl), "INSTANCE");
            final java.lang.reflect.Constructor<?> rightCtor =
                    XposedHelpers.findClass(CLS_EITHER_RIGHT, cl)
                            .getConstructor(Object.class);

            boolean hooked = false;
            for (Method m : coordinator.getDeclaredMethods()) {
                if (!"checkBaseUpgrade".equals(m.getName()) || m.getParameterTypes().length != 1) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                    HookKit.fire("update", "更新检查");
                        try {
                            if (!Cfg.bool("blockUpdate", false)) {
                                return; // 开关关着 → 正常检查更新
                            }
                            param.setResult(rightCtor.newInstance(upToDate));
                        } catch (Throwable t) {
                            Dm.log("update killer build failed: " + t);
                        }
                    }
                });
                hooked = true;
            }
            if (hooked) {
                HookKit.reg("update", "checkBaseUpgrade -> UpToDate");
            } else {
                HookKit.miss("update", "checkBaseUpgrade",
                        "方法名对不上，实际: "
                                + HookKit.signatures(coordinator, "checkBaseUpgrade"));
            }
        } catch (Throwable t) {
            HookKit.fail("update", "checkBaseUpgrade", t);
        }
    }
}
