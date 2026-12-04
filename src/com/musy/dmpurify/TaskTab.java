package com.musy.dmpurify;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 去掉任务中心入口：把底部导航里的 `MainPage.Task` 那一项摘掉。
 *
 * 落点依据（官方 1.0.11 静态分析，MainScreenKt）：
 *   - 底部 Tab 的唯一数据来源是 `MainPage.getEntries()`（bottom nav lambda 里
 *     各一次）。getEntries() 返回类型声明是 `Lkotlin/enums/EnumEntries;`。
 *   - ⚠️ 至今踩过两个坑（都已修）：
 *       a) 直接塞 `ArrayList` 会 `ClassCastException: Return value's type does
 *          not match`——因为 app 里 getEntries 被 R8 混淆成
 *          `MerliendZontaltBralear.getEntries()`，接口实现会对返回类型做精确
 *          侦测；必须返回真正的 `EnumEntries` 实现（即 `EnumEntriesList`）。
 *       b) MainPage 的 id 字段是小写 `"task"`（构造第3参），不是 `"Task"`。
 *   - 绝不动 MainPage.values()/WhenMappings，那会破坏序数 switch。
 *     这里只换 getEntries() 的返回值。
 */
final class TaskTab {

    /** 重复安装保护：同一进程里只挂一次，避免回调链重复执行。 */
    private static volatile boolean sInstalled = false;

    private static final String CLS_PAGE = "com.yy.myuko.shared.presentation.screen.main.MainPage";
    private static final String CLS_ENTRIES = "kotlin.enums.EnumEntriesList";
    /** 过滤成功只记一次日志，避免每次重组都刷屏 */
    private static volatile boolean logged = false;

    private TaskTab() {
    }

    static boolean install(final ClassLoader cl) {
        if (sInstalled) {
            return true;   // 已装过，直接返回
        }
        sInstalled = true;
        // 任务栏去留由设置开关实时控制：hook 永远装上，但每次 getEntries()
        // 被调用（页面渲染）时现场判断 hideTaskTab。
        //   true  -> 摘掉 Task，只剩 首页/新片/我的
        //   false -> 全部保留（4 个 Tab）
        // 不在 install() 时机决定，因为那时 app 刚启动、Dm.app()/广播配置可能
        // 还没就绪；渲染期判断才能读到用户改的开关。
        try {
            final Class<?> page = XposedHelpers.findClass(CLS_PAGE, cl);
            final Class<?> entriesImpl = XposedHelpers.findClass(CLS_ENTRIES, cl);
            final java.lang.reflect.Method getId = page.getMethod("getId");

            // EnumEntriesList(E[]) —— 用反射拿构造，以为返回真正的 EnumEntries
            final Constructor<?> entriesCtor = entriesImpl
                    .getDeclaredConstructor(Enum[].class);
            entriesCtor.setAccessible(true);

            XposedBridge.hookAllMethods(page, "getEntries", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                    HookKit.fire("taskTab", "MainPage.getEntries");
                    Object ret = param.getResult();
                    boolean hide = Cfg.getBool("hideTaskTab", false);
                    if (!(ret instanceof Iterable)) {
                        return;
                    }
                    // 渲染期现场读开关：hideTaskTab=true 才摘任务，false 保留。
                    if (!hide) {
                        return; // 保留原样，任务栏 4 个都在
                    }
                    int n = 0;
                    java.util.List<Enum<?>> out = new ArrayList<Enum<?>>();
                    for (Object o : (Iterable<?>) ret) {
                        if (o instanceof Enum) {
                            n++;
                            String id;
                            try {
                                id = (String) getId.invoke(o);
                            } catch (Throwable t) {
                                id = null;
                            }
                            if (id == null || !"task".equalsIgnoreCase(id)) {
                                out.add((Enum<?>) o);
                            }
                        }
                    }
                    if (out.size() == n) {
                        return; // 没有任务项要摘，别重复包装
                    }
                    // 用 EnumEntriesList 包一层，保持声明返回类型
                    Enum<?>[] arr = out.toArray(new Enum<?>[0]);
                    Object filtered;
                    try {
                        filtered = entriesCtor.newInstance(new Object[]{arr});
                    } catch (Throwable t) {
                        Dm.log("task-tab: ctor failed: " + t);
                        return;
                    }
                    param.setResult(filtered);
                    if (!logged) {
                        logged = true;
                        Dm.log("task-tab: filtered getEntries -> EnumEntriesList("
                                + out.size() + "/" + n + ")");
                    }
                }
            });
            HookKit.reg("taskTab", "MainPage.getEntries");
            return true;
        } catch (Throwable t) {
            HookKit.fail("taskTab", "MainPage.getEntries", t);
            return false;
        }
    }
}