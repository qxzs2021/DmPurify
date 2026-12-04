package com.musy.dmpurify;

import android.content.Context;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 关掉官方包自带的加固（RAIJIN SHIELD / com.android.support.runtime.*）。
 *
 * 官方 1.0.11 跟无双那版最大的区别：这套加固**几乎全是 Java 实现的**
 * （只有 1 个 native 小助手 n057029296()I），而且真的注册进了 manifest：
 *   <provider ... android:name="com.android.support.runtime.SupportInitProvider" initOrder="999">
 *   <activity ... android:name="com.android.support.runtime.SupportBlockActivity">
 * runAll(Context) 会依次跑 checkRoot / checkEmulator / checkDebugger /
 * checkFrida* / checkHook* / checkSignature / checkVirtualApp / checkPacketCapture …
 * 任一命中就回一个 threat 位，Java 侧调 SupportLoader.onThreatDetected → 弹拦截页。
 *
 * 对 root / LSPosed 环境来说这些检测必然命中，所以要在运行期让它整条失效：
 *   1) SupportInitProvider.onCreate -> 直接返回 true（加固连初始化都不做）
 *   2) SupportGuard.runAll()/runAll(Context) -> 0（任何时候都"无威胁"）
 *   3) SupportLoader.onThreatDetected -> 吞掉
 *   4) SupportBlockActivity.launchBlock -> 不弹拦截页
 */
final class GuardOff {

    // 每个 hook 独立记录成功状态：只对失败的补装，绝不重复安装已成功的。
    private static volatile boolean sProviderOk = false;
    private static volatile boolean sRunAllOk = false;
    private static volatile boolean sRunAllCtxOk = false;
    private static volatile boolean sThreatOk = false;
    private static volatile boolean sBlockOk = false;

    private static final String PROVIDER = "com.android.support.runtime.SupportInitProvider";
    private static final String GUARD = "com.android.support.runtime.SupportGuard";
    private static final String LOADER = "com.android.support.runtime.SupportLoader";
    private static final String BLOCK = "com.android.support.runtime.SupportBlockActivity";

    private GuardOff() {
    }

    static void install(ClassLoader cl) {
        // 加固检测强制关闭（root/LSPosed 环境下必然命中），不做开关判断。
        // 每个 hook 独立幂等：已成功的跳过，只补装失败的。
        Dm.log("guard-off: installing hooks (guard forced-on, idempotent)");

        // 1) 初始化 Provider：让它"成功返回"但不执行任何东西
        if (!sProviderOk) try {
            XposedHelpers.findAndHookMethod(PROVIDER, cl, "onCreate", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(Boolean.TRUE);
                    Dm.log("guard: BLOCKED SupportInitProvider.onCreate（加固跳过初始化）");
                }
            });
            sProviderOk = true; HookKit.reg("guard", "SupportInitProvider.onCreate");
            Dm.log("guard: hooked SupportInitProvider.onCreate");
        } catch (Throwable t) {
            HookKit.fail("guard", "SupportInitProvider.onCreate", t);
            Dm.log("guard: hook provider failed: " + t);
        }

        // 2) runAll 两个重载都返回 0
        if (!sRunAllOk) try {
            XposedHelpers.findAndHookMethod(GUARD, cl, "runAll", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    HookStatus.markEntered("guard");
                    param.setResult(0);
                }
            });
            sRunAllOk = true; HookKit.reg("guard", "SupportGuard.runAll()");
            Dm.log("guard: hooked SupportGuard.runAll()");
        } catch (Throwable t) {
            HookKit.fail("guard", "SupportGuard.runAll()", t);
            Dm.log("guard: hook runAll() failed: " + t);
        }
        if (!sRunAllCtxOk) try {
            XposedHelpers.findAndHookMethod(GUARD, cl, "runAll", Context.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(0);
                }
            });
            sRunAllCtxOk = true; HookKit.reg("guard", "SupportGuard.runAll(Context)");
            Dm.log("guard: hooked SupportGuard.runAll(Context)");
        } catch (Throwable t) {
            HookKit.fail("guard", "SupportGuard.runAll(Context)", t);
            Dm.log("guard: hook runAll(Context) failed: " + t);
        }

        // 3) 威胁上报吞掉
        if (!sThreatOk) try {
            XposedHelpers.findAndHookMethod(LOADER, cl, "onThreatDetected",
                    int.class, String.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(null);
                        }
                    });
            sThreatOk = true; HookKit.reg("guard", "SupportLoader.onThreatDetected");
            Dm.log("guard: hooked SupportLoader.onThreatDetected");
        } catch (Throwable t) {
            HookKit.fail("guard", "SupportLoader.onThreatDetected", t);
            Dm.log("guard: hook onThreatDetected failed: " + t);
        }

        // 4) 拦截页永不弹出
        if (!sBlockOk) try {
            XposedHelpers.findAndHookMethod(BLOCK, cl, "launchBlock",
                    int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(null);
                            Dm.log("guard: BLOCKED launchBlock t=" + param.args[0]
                                    + " s=" + param.args[1]);
                        }
                    });
            sBlockOk = true; HookKit.reg("guard", "SupportBlockActivity.launchBlock");
            Dm.log("guard: hooked SupportBlockActivity.launchBlock");
        } catch (Throwable t) {
            HookKit.fail("guard", "SupportBlockActivity.launchBlock", t);
            Dm.log("guard: hook launchBlock failed: " + t);
        }

        int ok = (sProviderOk?1:0) + (sRunAllOk?1:0) + (sRunAllCtxOk?1:0)
                + (sThreatOk?1:0) + (sBlockOk?1:0);
        Dm.log("guard-off installed (" + ok + "/5), only failed hooks are retried");
    }
}