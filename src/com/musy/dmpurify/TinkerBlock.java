package com.musy.dmpurify;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 阻止 Tinker 热更新补丁加载（开关：blockTinker）。
 *
 * ==========================================================
 * 为什么必须拦：
 *   动漫共和国用腾讯 Tinker 做热更新。补丁下到
 *   /data/data/<包名>/tinker/patch-xxx/ 后，下次冷启动会用它替换 APK 里的类。
 *   APK 文件不变，但运行时执行的代码变了 —— 于是按 APK 静态分析写的 hook
 *   （类名/方法签名）全部落空，表现为「配置全对但所有功能失效」。
 * ==========================================================
 *
 * 加载链路（从反编译 smali 读出来的）：
 *
 *   TinkerApplication.attachBaseContext
 *     -> loadTinker()
 *          -> 反射 Class.forName(loaderClassName).getMethod("tryLoad")
 *               -> TinkerLoader.tryLoad(TinkerApplication) -> Intent
 *                    +- ShareTinkerInternals.isTinkerEnabled(getTinkerFlags())
 *                    |     ^ 0 = 不启用 -> 直接 return，补丁一个字节都不读
 *                    +- SharePatchFileUtil.getPatchDirectory(context)
 *                    +- SharePatchFileUtil.getPatchInfoFile(patchDir) <- patch_meta.info
 *                    +- SharePatchFileUtil.isLegalFile(file)
 *                    |     ^ exists + canRead + isFile + length>0
 *                    +- 读 patch-xxx/tinker_classN.apk -> 换 dex
 *
 * ==========================================================
 * 五层拦截（越靠前越彻底，任何一层生效即可）：
 *
 *   L1  TinkerApplication.getTinkerFlags() -> 0
 *       让 isTinkerEnabled() 判 false，tryLoad 第一关就 return
 *   L2  TinkerLoader.tryLoad() -> null
 *       即使绕过 L1，加载器也不产出任何 Intent
 *   L3  Tinker.loadPatch / applyPatch -> false
 *       挡住后续手动加载
 *   L4  Tinker.isTinkerEnabled() -> false
 *       挡住上层业务查询
 *   L5  SharePatchFileUtil.isLegalFile() -> false
 *       最后一道：任何补丁文件校验都失败
 *
 * ==========================================================
 * 开关策略（踩过的坑）：
 *   L1 在 Application 构造期被调用，**那个阶段不能做文件 I/O**，否则 App 秒退。
 *   所以 L1 首次调用用安装时的缓存值，之后改为实时读配置。
 *   L2~L5 全部实时读配置，改开关立刻生效。
 */
final class TinkerBlock {

    /** 重复安装保护：同一进程里只挂一次，避免回调链重复执行。 */
    private static volatile boolean sInstalled = false;
    private static volatile boolean s_hookGetTinkerFlagsOk = false;
    private static volatile boolean s_hookTryLoadOk = false;
    private static volatile boolean s_hookLoadPatchOk = false;
    private static volatile boolean s_hookIsTinkerEnabledOk = false;
    private static volatile boolean s_hookIsLegalFileOk = false;
    private static volatile boolean s_hookHotplugCoordinatorOk = false;
    private static volatile boolean s_hookRescueHotplugOk = false;
    private static volatile boolean s_hookLoadLocalPatchOk = false;
    private static volatile boolean s_hookPatchUpdateOk = false;

    private static final String CLS_APP =
            "com.tencent.tinker.loader.app.TinkerApplication";
    private static final String CLS_LOADER =
            "com.tencent.tinker.loader.TinkerLoader";
    private static final String CLS_TINKER =
            "com.tencent.tinker.lib.tinker.Tinker";
    private static final String CLS_PATCH_UTIL =
            "com.tencent.tinker.loader.shareutil.SharePatchFileUtil";

    /** 安装时的开关快照：只有 L1 首次调用会用到（构造期不能读文件）。 */
    /** 目标应用的 ClassLoader（noUpdate 找类要用它，不能用模块自己的）。 */
    private static volatile ClassLoader sTargetCl = null;

    private static volatile boolean sFlagPhaseBlock = true;

    /** L1 是否已经调用过（构造期只发生一次）。 */
    private static volatile boolean sFlagCalled = false;

    private TinkerBlock() {
    }

    static void install(final ClassLoader cl) {
        if (sInstalled) {
            return;
        }
        sTargetCl = cl;
        sFlagPhaseBlock = Cfg.bool("blockTinker", true);
        Dm.log("tinker: installing hooks (blockTinker=" + sFlagPhaseBlock + ")");

        // 只在整轮没有任何 hook 失败时才标记装好；否则下次仍会重试补装，
        // 避免"某一层没挂上却因为 sInstalled=true 永不重试"（2.8 的病根）。
        int failBefore = HookKit.failureCount();
        hookGetTinkerFlags(cl);
        hookTryLoad(cl);
        hookLoadPatch(cl);
        hookIsTinkerEnabled(cl);
        hookIsLegalFile(cl);
        hookHotplugCoordinator(cl);
        hookRescueHotplug(cl);
        hookLoadLocalPatch(cl);
        hookPatchUpdate(cl);
        int failAfter = HookKit.failureCount();
        int okCount = 0;
        if (s_hookGetTinkerFlagsOk) okCount++;
        if (s_hookTryLoadOk) okCount++;
        if (s_hookLoadPatchOk) okCount++;
        if (s_hookIsTinkerEnabledOk) okCount++;
        if (s_hookIsLegalFileOk) okCount++;
        if (s_hookHotplugCoordinatorOk) okCount++;
        if (s_hookRescueHotplugOk) okCount++;
        if (s_hookLoadLocalPatchOk) okCount++;
        if (s_hookPatchUpdateOk) okCount++;
        if (okCount == 9) {
            sInstalled = true;
        }
        Dm.log("tinker: hooks ok=" + okCount + "/9, newFails=" + (failAfter - failBefore)
                + " (failed hooks retried individually)");
    }

    /** L2~L5 用：实时读配置，改开关立刻生效。 */
    private static boolean live() {
        try {
            return Cfg.bool("blockTinker", true);
        } catch (Throwable t) {
            return sFlagPhaseBlock;
        }
    }

    // ---------------------------------------------------------------- L1

    /**
     * TinkerApplication.getTinkerFlags() -> 0
     *
     * smali 证明该方法只是读字段：
     *   iget v0, p0, TinkerApplication;->tinkerFlags:I
     * 返回 0 后 tryLoad 里 isTinkerEnabled(0) -> false -> 直接 return。
     *
     * 双模式：首次调用（构造期）用缓存值，之后实时读。
     */
    private static void hookGetTinkerFlags(final ClassLoader cl) {
        if (s_hookGetTinkerFlagsOk) return;  // 已成功装过，不重复安装
        try {
            XposedHelpers.findAndHookMethod(CLS_APP, cl, "getTinkerFlags",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            boolean block;
                            if (!sFlagCalled) {
                                sFlagCalled = true;
                                block = sFlagPhaseBlock;
                                Dm.log("tinker[L1]: 首次调用（构造期）用缓存值=" + block);
                            } else {
                                block = live();
                            }
                            if (!block) {
                                return;   // 开关关闭 -> 放行原值
                            }
                            HookStatus.markEntered("tinker");
                            param.setResult(0);
                            Dm.log("tinker[L1]: getTinkerFlags -> 0（补丁加载被拦截）");
                        }
                    });
            Dm.log("tinker[L1]: hooked getTinkerFlags");
            HookKit.reg("tinker", "getTinkerFlags");
        s_hookGetTinkerFlagsOk = true;
        } catch (Throwable t) {
            Dm.log("tinker[L1]: hook 失败 " + t);
            HookKit.fail("tinker", "getTinkerFlags", t);
        }
    }

    // ---------------------------------------------------------------- L2

    /**
     * TinkerLoader.tryLoad(TinkerApplication) -> null
     *
     * 返回类型是 Intent。null = 「没有需要处理的补丁」，
     * TinkerApplication 拿到 null 后不会调 TinkerService。
     */
    private static void hookTryLoad(final ClassLoader cl) {
        if (s_hookTryLoadOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> loader = XposedHelpers.findClass(CLS_LOADER, cl);
            XposedBridge.hookAllMethods(loader, "tryLoad", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("tinkerTryLoad");
                    param.setResult(null);
                    Dm.log("tinker[L2]: tryLoad -> null（补丁加载中止）");
                }
            });
            Dm.log("tinker[L2]: hooked TinkerLoader.tryLoad");
            HookKit.reg("tinkerTryLoad", "tryLoad");
        s_hookTryLoadOk = true;
        } catch (Throwable t) {
            Dm.log("tinker[L2]: hook 失败 " + t);
            HookKit.fail("tinkerTryLoad", "tryLoad", t);
        }
    }

    // ---------------------------------------------------------------- L3

    /** Tinker.loadPatch / applyPatch -> false（挡住后续手动加载）。 */
    private static void hookLoadPatch(final ClassLoader cl) {
        if (s_hookLoadPatchOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> tk = XposedHelpers.findClass(CLS_TINKER, cl);
            for (final String m : new String[]{"loadPatch", "applyPatch"}) {
                try {
                    XposedBridge.hookAllMethods(tk, m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!live()) {
                                return;
                            }
                            HookStatus.markEntered("tinker");
                            param.setResult(Boolean.FALSE);
                            Dm.log("tinker[L3]: Tinker." + m + " -> false");
                        }
                    });
                    Dm.log("tinker[L3]: hooked Tinker." + m);
                } catch (Throwable t) {
                    Dm.log("tinker[L3]: hook " + m + " 失败 " + t);
                }
            }
        s_hookLoadPatchOk = true;
        } catch (Throwable t) {
            Dm.log("tinker[L3]: Tinker 类缺失 " + t);
        }
    }

    // ---------------------------------------------------------------- L4

    /** Tinker.isTinkerEnabled() -> false（挡住上层业务查询）。 */
    private static void hookIsTinkerEnabled(final ClassLoader cl) {
        if (s_hookIsTinkerEnabledOk) return;  // 已成功装过，不重复安装
        try {
            XposedHelpers.findAndHookMethod(CLS_TINKER, cl, "isTinkerEnabled",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!live()) {
                                return;
                            }
                            param.setResult(Boolean.FALSE);
                        }
                    });
            Dm.log("tinker[L4]: hooked Tinker.isTinkerEnabled");
        s_hookIsTinkerEnabledOk = true;
        } catch (Throwable t) {
            Dm.log("tinker[L4]: hook 失败 " + t);
        }
    }

    // ---------------------------------------------------------------- L5

    /**
     * SharePatchFileUtil.isLegalFile(File) -> false
     *
     * 最后一道软锁。原逻辑：
     *   exists() && canRead() && isFile() && length()>0
     * 直接返回 false，任何补丁文件都「不合法」。
     */
    private static void hookIsLegalFile(final ClassLoader cl) {
        if (s_hookIsLegalFileOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> util = XposedHelpers.findClass(CLS_PATCH_UTIL, cl);
            XposedBridge.hookAllMethods(util, "isLegalFile", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("tinkerLegal");
                    param.setResult(Boolean.FALSE);
                }
            });
            Dm.log("tinker[L5]: hooked SharePatchFileUtil.isLegalFile -> false");
            HookKit.reg("tinkerLegal", "isLegalFile");
        s_hookIsLegalFileOk = true;
        } catch (Throwable t) {
            Dm.log("tinker[L5]: hook 失败 " + t);
            HookKit.fail("tinkerLegal", "isLegalFile", t);
        }
    }

    /**
     * 构造合法的"没有更新"返回值：arrow.core.Either.Right(PatchUpdateResult$NoUpdate.INSTANCE)
     *
     * 为什么这么绕（实测踩了两次坑）：
     *   HotplugCoordinator.run() 的返回类型是 **arrow.core.Either**，
     *   smali 证据（HotplugBusinessExtender$doRunning$1）：
     *     check-cast p1, Larrow/core/Either;
     *     instance-of v1, p1, Larrow/core/Either$Right;
     *     -> getValue() -> check-cast 成 PatchUpdateResult
     *   所以：
     *     返回 null          -> 上层 when 抛 NoWhenBranchMatchedException，崩溃
     *     返回 NoUpdate      -> ClassCastException: cannot be cast to Either，崩溃
     *     返回 Right(NoUpdate) -> 走 Right 分支，拿到 NoUpdate，正常结束
     */
    private static Object noUpdate() {
        return eitherRight("com.yy.myuko.business.hotplug.model.PatchUpdateResult$NoUpdate");
    }

    /**
     * 构造 arrow.core.Either.Right(payload)，payload 取该类的 INSTANCE 单例。
     *
     * 这三个 usecase 的返回类型（smali 已核实）都是 Either<HotplugError, X>：
     *   RescueHotplugUseCase  -> Either<_, Unit>
     *   LoadLocalPatchUseCase -> Either<_, PatchUpdateResult>
     *   PatchUpdateUseCase    -> Either<_, PatchUpdateResult>
     * 上层一律 when(Left/Right)，塞 null 会抛 NoWhenBranchMatchedException。
     *
     * 失败返回 null，调用方必须据此放行，绝不能 setResult(null)。
     */
    private static Object eitherRight(String payloadClassName) {
        try {
            ClassLoader cl = sTargetCl;
            if (cl == null) {
                Dm.log("eitherRight: sTargetCl 为 null");
                return null;
            }
            Class<?> payloadCls = XposedHelpers.findClass(payloadClassName, cl);
            Object payload = XposedHelpers.getStaticObjectField(payloadCls, "INSTANCE");
            Class<?> rightCls = XposedHelpers.findClass("arrow.core.Either$Right", cl);
            Object right = XposedHelpers.newInstance(rightCls, payload);
            if (right != null) return right;
            Dm.log("eitherRight: Either$Right 构造返回 null");
        } catch (Throwable t) {
            Dm.log("eitherRight 构造失败(" + payloadClassName + "): " + HookKit.desc(t));
        }
        return null;
    }

    /**
     * 尝试拦截 HotplugCoordinator.run()。
     *
     * 关键安全约束：**绝对不能把 null 交给宿主**。
     * run() 返回 arrow.core.Either，上层是 when 表达式：
     *   is Left  -> 处理错误
     *   is Right -> 正常
     *   其它（含 null） -> throw NoWhenBranchMatchedException 直接崩溃。
     *
     * 所以构造失败时宁可放行宿主（让它自己跑），也不能返回 null。
     * 这正是「有时候开启功能直接闪退」的根因：构造成功与否取决于运行期，
     * 失败的那次就把 null 塞给了宿主。
     */
    private static boolean tryBlockHotplugCoordinator(Object param) {
        Object result = noUpdate();
        if (result == null) {
            Dm.log("hotplug[1]: 无法构造合法返回值，放行宿主（不拦截）");
            return false;
        }
        ((XC_MethodHook.MethodHookParam) param).setResult(result);
        return true;
    }

    // ---------------------------------------------------------------- Hotplug 链路
    //
    // 实测发现动漫共和国有**第二套热更新**：Hotplug Rescue。
    // 它和 Tinker 是不同的代码路径，但最终仍调 Tinker 的 TinkerInstaller。
    //
    // 日志证据（真机）：
    //   Hotplug.Rescue: 开始执行救援热更 baseVersion=1.0.11
    //   Hotplug.Download: 下载完成 fileSize=76443596
    //   Hotplug.LoadReporter: onLoadPatchListenerReceiveFail errorCode=-1
    //   Hotplug.Coordinator: 救援热更成功 result=PatchApplied
    //
    // 类与方法（从反编译 smali 确认）：
    //   com.yy.myuko.business.hotplug.core.HotplugCoordinator.run(Continuation)
    //   com.yy.myuko.business.hotplug.core.usecase.RescueHotplugUseCase.invoke(PatchCheckRequest, Continuation)
    //   com.yy.myuko.business.hotplug.core.usecase.LoadLocalPatchUseCase.invoke(Continuation)
    //   com.yy.myuko.business.hotplug.core.usecase.PatchUpdateUseCase.invoke(PatchCheckRequest, PatchAction$PatchUpdate, Continuation)
    //
    // 拦截策略：让入口直接返回"无事可做"，补丁既不下载也不应用。

    private static final String CLS_HOTPLUG_COORD =
            "com.yy.myuko.business.hotplug.core.HotplugCoordinator";
    private static final String CLS_RESCUE =
            "com.yy.myuko.business.hotplug.core.usecase.RescueHotplugUseCase";
    private static final String CLS_LOAD_LOCAL =
            "com.yy.myuko.business.hotplug.core.usecase.LoadLocalPatchUseCase";
    private static final String CLS_PATCH_UPDATE =
            "com.yy.myuko.business.hotplug.core.usecase.PatchUpdateUseCase";

    /** Hotplug 入口拦截：run() 直接返回，不检查不下载。 */
    private static void hookHotplugCoordinator(final ClassLoader cl) {
        if (s_hookHotplugCoordinatorOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> c = XposedHelpers.findClass(CLS_HOTPLUG_COORD, cl);
            XposedBridge.hookAllMethods(c, "run", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("hotplug");
                    // 只有确实构造出合法的 Either.Right 才拦截；
                    // 构造失败必须放行，否则 null 会让宿主 when 抛
                    // NoWhenBranchMatchedException 崩溃。
                    tryBlockHotplugCoordinator(param);
                }
            });
            Dm.log("hotplug[1]: hooked HotplugCoordinator.run");
            HookKit.reg("hotplug", "Coordinator.run");
        s_hookHotplugCoordinatorOk = true;
        } catch (Throwable t) {
            Dm.log("hotplug[1]: hook 失败（类缺失属正常，可能没这功能） " + t);
        }
    }

    /** Rescue 热更（下载 76MB 补丁那条路）拦截。 */
    private static void hookRescueHotplug(final ClassLoader cl) {
        if (s_hookRescueHotplugOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> c = XposedHelpers.findClass(CLS_RESCUE, cl);
            XposedBridge.hookAllMethods(c, "invoke", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("hotplugRescue");
                    // RescueHotplugUseCase 返回 Either<HotplugError, Unit>：
                    // 必须给 Right(Unit)，给 null 会让上层 when 崩溃。
                    Object rightUnit = eitherRight("kotlin.Unit");
                    if (rightUnit == null) {
                        Dm.log("hotplug[2]: 无法构造 Right(Unit)，放行宿主");
                        return;
                    }
                    param.setResult(rightUnit);
                    Dm.log("hotplug[2]: RescueHotplugUseCase.invoke -> Right(Unit)（救援热更被拦截）");
                }
            });
            Dm.log("hotplug[2]: hooked RescueHotplugUseCase.invoke");
            HookKit.reg("hotplugRescue", "Rescue.invoke");
        s_hookRescueHotplugOk = true;
        } catch (Throwable t) {
            Dm.log("hotplug[2]: hook 失败 " + t);
        }
    }

    /** 本地补丁加载拦截（补丁已在缓存里时走这条路）。 */
    private static void hookLoadLocalPatch(final ClassLoader cl) {
        if (s_hookLoadLocalPatchOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> c = XposedHelpers.findClass(CLS_LOAD_LOCAL, cl);
            XposedBridge.hookAllMethods(c, "invoke", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("hotplugLocal");
                    // LoadLocalPatchUseCase 返回 Either<HotplugError, PatchUpdateResult>：
                    // 用 Right(NoUpdate) 表示"没有可加载的补丁"。
                    Object right = noUpdate();
                    if (right == null) {
                        Dm.log("hotplug[3]: 无法构造 Right(NoUpdate)，放行宿主");
                        return;
                    }
                    param.setResult(right);
                    Dm.log("hotplug[3]: LoadLocalPatchUseCase.invoke -> Right(NoUpdate)（本地补丁加载被拦截）");
                }
            });
            Dm.log("hotplug[3]: hooked LoadLocalPatchUseCase.invoke");
            HookKit.reg("hotplugLocal", "LoadLocal.invoke");
        s_hookLoadLocalPatchOk = true;
        } catch (Throwable t) {
            Dm.log("hotplug[3]: hook 失败 " + t);
        }
    }

    /** 补丁更新流程拦截。 */
    private static void hookPatchUpdate(final ClassLoader cl) {
        if (s_hookPatchUpdateOk) return;  // 已成功装过，不重复安装
        try {
            Class<?> c = XposedHelpers.findClass(CLS_PATCH_UPDATE, cl);
            XposedBridge.hookAllMethods(c, "invoke", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!live()) {
                        return;
                    }
                    HookStatus.markEntered("hotplugUpdate");
                    // PatchUpdateUseCase 返回 Either<HotplugError, PatchUpdateResult>：
                    // 同样必须给 Right(NoUpdate)，给 null 会让上层 when 崩溃。
                    Object right = noUpdate();
                    if (right == null) {
                        Dm.log("hotplug[4]: 无法构造 Right(NoUpdate)，放行宿主");
                        return;
                    }
                    param.setResult(right);
                    Dm.log("hotplug[4]: PatchUpdateUseCase.invoke -> Right(NoUpdate)（补丁更新被拦截）");
                }
            });
            Dm.log("hotplug[4]: hooked PatchUpdateUseCase.invoke");
            HookKit.reg("hotplugUpdate", "PatchUpdate.invoke");
        s_hookPatchUpdateOk = true;
        } catch (Throwable t) {
            Dm.log("hotplug[4]: hook 失败 " + t);
        }
    }

}
