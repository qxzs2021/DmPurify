package com.musy.dmpurify;

import android.app.Activity;
import android.app.Application;
import android.content.Context;

import com.musy.dmpurify.core.ConfigStore;
import com.musy.dmpurify.core.ConfigKeys;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 把宿主「关于我们」入口改造成「净化助手」。
 *
 * 载体 = 宿主 AboutUsScreen（AboutUsRouter 已注册在宿主 NavGraph，是真实 Navigation 页面，
 * 转场动效 / 系统返回键 / NavBar 标题栏全部宿主原生）。
 * 净化模式打开时，hook 把页面内容替换为净化开关列表（宿主 SwitchCell），标题改「净化助手」；
 * 非净化模式放行原「关于我们」逻辑。
 */
public final class HostSettingsHooks {

    private static final String TARGET = "com.sdmnfowa.soad.p1";
    private static final String SETTINGS_KT =
            "com.yy.myuko.shared.presentation.screen.setting.SettingScreenKt";
    private static final String ABOUT_US_KT =
            "com.yy.myuko.shared.presentation.screen.aboutus.AboutUsKt";
    private static final String DARK_MODE_KT =
            "com.yy.myuko.shared.presentation.screen.setting.DarkModeScreenKt";

    private static volatile boolean purifyMode;
    private static volatile int purifyGeneration;
    private static final android.os.Handler HANDLER =
            new android.os.Handler(android.os.Looper.getMainLooper());

    /**
     * 净化页渲染行时置位：让 SwitchCell 不再画自己的 bgColorContainer 背景。
     *
     * 原因：SwitchCell 内部固定执行 clip(mediumSmall) + background(bgColorContainer)，
     * 每行都是独立圆角卡片；即使行间距归零，接缝处仍能看到弧形缺口，暗色下尤其明显。
     * 外层 SettingSection 已经画了一整张卡片，这里把行背景置为透明，
     * 视觉上就变成宿主设置页那种「一张卡 + 多行 + 分割线」。
     */
    private static final ThreadLocal<Boolean> ROW_BG_SUPPRESSED = new ThreadLocal<Boolean>() {
        @Override protected Boolean initialValue() { return Boolean.FALSE; }
    };
    private static final Object CONTEXT_LOCK = new Object();
    private static volatile boolean hostContextReady;
    private static final Map<String, Boolean> PURIFY_STATE =
            new java.util.concurrent.ConcurrentHashMap<>();
    // Compose-observable state per switch. Updates trigger recomposition of the host SwitchCell.
    private static final Map<String, Object> COMPOSE_SWITCH_STATES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static volatile XC_LoadPackage.LoadPackageParam loadPackage;
    private static volatile Activity resumedActivity;
    private static volatile boolean installed;
    private static final Set<ClassLoader> HOOKED_LOADERS =
            Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());

    private HostSettingsHooks() { }

    public static synchronized void install(XC_LoadPackage.LoadPackageParam param) {
        if (param == null || installed) return;
        installed = true;
        loadPackage = param;
        Dm.log("host settings: install process=" + param.processName);
        hookApplicationAttach();
        hookActivityLifecycle();
        if (Init.isMainProcess(param)) {
            ClassLoader cl = param.classLoader;
            installEntryHook(cl);
            installAboutUsHook(cl);
            installRowBackgroundSuppressor(cl);
            // 不依赖 hook 时机，主动轮询拿 Context（MMKV/配置就绪的前提）
            ensureHostContextAsync();
        }
    }

    // ------------------------------------------------------------ 初始化

    private static void hookApplicationAttach() {
        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            Context context = (Context) param.args[0];
                            if (context == null || !TARGET.equals(context.getPackageName())) return;
                            XC_LoadPackage.LoadPackageParam lp = loadPackage;
                            if (lp == null || !Init.isMainProcess(lp)) return;
                            initHostContext(context);
                        }
                    });
        } catch (Throwable t) {
            Dm.e("host settings: app attach hook failed", t);
        }
    }

    /**
     * 主动拿宿主 Application 并初始化 Context（轮询兜底）。
     *
     * 不能只依赖 hook：实测 Application.attach 在 LSPosed 注入前已执行完毕，
     * 回调不触发；Activity.onResume 也可能被子类 override 绕过。
     * 结果就是 MMKV 一直没初始化，所有配置读取都返回默认值。
     * 这里直接用 ActivityThread.currentApplication() 轮询，不依赖任何 hook 时机。
     */
    private static void ensureHostContextAsync() {
        // 先同步试一次：多数情况下 LSPosed 注入时 Application 已存在
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getMethod("currentApplication");
            m.setAccessible(true);
            Object app = m.invoke(null);
            Dm.log("host settings: currentApplication=" + (app == null ? "null" : app.getClass().getName()));
            if (app instanceof Context) {
                initHostContext((Context) app);
                if (hostContextReady) return;
            }
        } catch (Throwable t) {
            Dm.log("host settings: currentApplication 反射失败 " + HookKitDesc(t));
        }

        final android.os.Handler handler;
        try {
            handler = new android.os.Handler(android.os.Looper.getMainLooper());
        } catch (Throwable t) {
            Dm.log("host settings: Handler 创建失败 " + HookKitDesc(t));
            return;
        }
        handler.postDelayed(new Runnable() {
            private int attempts = 0;

            @Override public void run() {
                if (hostContextReady) return;
                if (attempts >= 60) {
                    Dm.log("host settings: context 轮询放弃（60 次仍未就绪）");
                    return;
                }
                attempts++;
                try {
                    Class<?> at = Class.forName("android.app.ActivityThread");
                    Method m = at.getMethod("currentApplication");
                    m.setAccessible(true);
                    Object app = m.invoke(null);
                    if (app instanceof Context) {
                        initHostContext((Context) app);
                        if (hostContextReady) {
                            Dm.log("host settings: context 由轮询取得（第 " + attempts + " 次）");
                            return;
                        }
                    }
                } catch (Throwable t) {
                    if (attempts == 1 || attempts % 20 == 0) {
                        Dm.log("host settings: 轮询异常 " + HookKitDesc(t));
                    }
                }
                handler.postDelayed(this, 250L);
            }
        }, 250L);
    }

    /** 异常摘要（Dm 里只有 e()，这里要一行文本）。 */
    private static String HookKitDesc(Throwable t) {
        if (t == null) return "null";
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }

    /**
     * 宿主 Context 初始化（幂等）。
     *
     * 功能 hook 现在由 Init.handleLoadPackage 直接安装，可能早于 Application.attach 回调，
     * 所以除了 attach 回调外，Activity.onResume 也补调一次，确保 Cfg 读配置前
     * ConfigStore 与 MMKV 已经就绪。全程只写宿主私有目录，不需要存储权限。
     */
    private static void initHostContext(Context context) {
        if (context == null) {
            Dm.log("host settings: initHostContext 收到 null");
            return;
        }
        synchronized (CONTEXT_LOCK) {
            if (hostContextReady) return;
            hostContextReady = true;
        }
        Dm.log("host settings: initHostContext 开始 pkg=" + context.getPackageName());
        try {
            // 这里刻意用 android.util.Log 直接打点：XLog 写文件在宿主早期可能阻塞，
            // 用它诊断“卡在哪一步”反而会掩盖真实位置。
            android.util.Log.i("DmPurify", "CTX step1 enter pkg=" + context.getPackageName());
            ConfigStore.setContext(context);
            android.util.Log.i("DmPurify", "CTX step2 setContext ok");
            // 不再初始化 MMKV：它的跨进程锁会在只读时卡死主线程。
            // 配置改用宿主私有目录 JSON（同样不需要存储权限）。
            android.util.Log.i("DmPurify", "CTX step3 store=" + ConfigStore.activeConfigPath());
            // 配置就绪优先：先打快照/触发提示，再做可能读写磁盘的建默认值
            Init.onConfigReady();
            android.util.Log.i("DmPurify", "CTX step4 configReady ok");
            // 建默认配置要读磁盘，放到后台，避免拖慢启动
            new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        FileCfg.ensureDefaultOnAppSide();
                        android.util.Log.i("DmPurify", "CTX step5 ensureDefault ok");
                    } catch (Throwable t) {
                        android.util.Log.e("DmPurify", "CTX ensureDefault failed", t);
                    }
                }
            }, "dmpurify-cfg-default").start();
        } catch (Throwable t) {
            android.util.Log.e("DmPurify", "CTX failed", t);
            Dm.e("host settings: host context init failed", t);
        }
    }

    private static void hookActivityLifecycle() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    Activity activity = (Activity) param.thisObject;
                    if (activity == null || !TARGET.equals(activity.getPackageName())) return;
                    resumedActivity = activity;
                    // 兜底：attach 回调未触发时，首个 Activity 起来就补做 Context 初始化
                    initHostContext(activity.getApplicationContext());
                    ClassLoader loader = activity.getClass().getClassLoader();
                    if (!hasHook(loader)) {
                        installEntryHook(loader);
                        installAboutUsHook(loader);
                    }
                }
            });
        } catch (Throwable t) {
            Dm.e("host settings: activity lifecycle hook failed", t);
        }
    }

    private static boolean hasHook(ClassLoader loader) {
        synchronized (HOOKED_LOADERS) { return HOOKED_LOADERS.contains(loader); }
    }

    // ------------------------------------------------------------ 入口：把「关于我们」改成「净化助手」

    private static void installEntryHook(ClassLoader loader) {
        if (loader == null) return;
        synchronized (HOOKED_LOADERS) {
            if (HOOKED_LOADERS.contains(loader)) return;
        }
        try {
            Class<?> function0 = XposedHelpers.findClass("kotlin.jvm.functions.Function0", loader);
            Class<?> composer = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
            // 宿主真实签名（smali 已核对）：
            //   SettingCell(String title, String value, boolean showArrow,
            //               boolean isLast, Function0 onClick, Composer, int, int)
            // 之前误写成 9 参（多一个 String），findAndHookMethod 直接抛 NoSuchMethod，
            // 入口 hook 从未装上 —— 表现为「净化助手」入口消失。
            XposedHelpers.findAndHookMethod(SETTINGS_KT, loader, "SettingCell",
                    String.class, String.class, boolean.class, boolean.class,
                    function0, composer, int.class, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                if ("关于我们".equals(String.valueOf(param.args[0]))) {
                                    param.args[0] = "净化助手";
                                    // 点击时置位净化模式，让 AboutUsScreen 渲染净化开关
                                    final Object originalOnClick = param.args[4];
                                    param.args[4] = Proxy.newProxyInstance(
                                            function0.getClassLoader(),
                                            new Class<?>[]{function0},
                                            (proxy, method, args) -> {
                                                if ("invoke".equals(method.getName())) {
                                                    purifyMode = true;
                                                    loadPurifyState();
                                                    try {
                                                        Method inv = originalOnClick.getClass()
                                                                .getMethod("invoke");
                                                        inv.invoke(originalOnClick);
                                                    } catch (Throwable t) {
                                                        Dm.e("host settings: onClick delegate failed", t);
                                                    }
                                                    return kotlinUnit(loader);
                                                }
                                                return proxyObjectMethod(proxy, method, args, "PurifyEntry");
                                            });
                                    Dm.log("host settings: 关于我们 renamed to 净化助手");
                                }
                            } catch (Throwable t) {
                                Dm.e("host settings: rename entry failed", t);
                            }
                        }
                    });
            synchronized (HOOKED_LOADERS) { HOOKED_LOADERS.add(loader); }
            Dm.log("host settings: entry hook installed");
        } catch (Throwable t) {
            Dm.e("host settings: entry hook failed", t);
        }
    }

    /**
     * 让 SwitchCell 的 bgColorContainer 在净化页里变成透明。
     *
     * 宿主 SwitchCell 固定调用 MyukoColorScheme.getBgColorContainer()，
     * 我们 hook 这个 getter：只有在「正在渲染净化页行」的窗口内才返回透明，
     * 其余任何地方（宿主自己的页面）都原样放行，不影响宿主表现。
     */
    private static void installRowBackgroundSuppressor(ClassLoader loader) {
        try {
            Class<?> scheme = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.theme.MyukoColorScheme", loader);
            XposedHelpers.findAndHookMethod(scheme, "getBgColorContainer-0d7_KjU",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            if (!Boolean.TRUE.equals(ROW_BG_SUPPRESSED.get())) return;
                            try {
                                param.setResult(transparentComposeColor(loader));
                            } catch (Throwable t) {
                                Dm.log("host settings: transparent color failed "
                                        + t.getClass().getSimpleName());
                            }
                        }
                    });
            Dm.log("host settings: row background suppressor installed");
        } catch (Throwable t) {
            Dm.e("host settings: row background suppressor failed", t);
        }
    }

    /** 构造 Compose Color(0x00000000) 的 long 值（完全透明）。 */
    private static Object transparentComposeColor(ClassLoader loader) throws Exception {
        Class<?> colorKt = XposedHelpers.findClass("androidx.compose.ui.graphics.ColorKt", loader);
        return colorKt.getMethod("Color", int.class).invoke(null, 0x00000000);
    }

    /**
     * 延迟复位净化模式。
     *
     * 返回导航动画期间页面仍可能重组，过早复位会让 AboutUsScreen 放行并露出原页面。
     * 等动画结束后再复位；同时用 generation 防止连续进出时旧任务误清新模式。
     */
    private static void schedulePurifyModeReset() {
        final int generation = ++purifyGeneration;
        HANDLER.postDelayed(() -> {
            if (generation == purifyGeneration) {
                purifyMode = false;
                Dm.log("host settings: purify mode reset after back");
            }
        }, 450L);
    }

    private static void loadPurifyState() {
        Map<String, String> values = ConfigStore.loadAll();
        PURIFY_STATE.clear();
        for (String key : ConfigKeys.ALL) {
            String v = values == null ? null : values.get(key);
            boolean on = "true".equalsIgnoreCase(v) || "1".equals(v)
                    || (v == null && "true".equals(ConfigKeys.defaultOf(key)));
            PURIFY_STATE.put(key, on);
        }
    }

    private static void savePurifyState(String key, boolean value) {
        PURIFY_STATE.put(key, value);
        ConfigStore.updateBoolean(key, value);
    }

    // ------------------------------------------------------------ AboutUsScreen 劫持

    private static void installAboutUsHook(ClassLoader loader) {
        if (loader == null) return;
        try {
            Class<?> function0 = XposedHelpers.findClass("kotlin.jvm.functions.Function0", loader);
            Class<?> composer = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
            XposedHelpers.findAndHookMethod(ABOUT_US_KT, loader, "AboutUsScreen",
                    function0, composer, int.class, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (!purifyMode) return;
                            try {
                                Object onBack = param.args[0];
                                Object composerArg = param.args[1];
                                renderPurifyScreen(loader, onBack, composerArg);
                                param.setResult(kotlinUnit(loader));
                                Dm.log("host settings: purify screen rendered");
                            } catch (Throwable t) {
                                purifyMode = false;
                                Dm.e("host settings: render purify failed", t);
                            }
                        }
                    });
            Dm.log("host settings: aboutus hook installed");
        } catch (Throwable t) {
            Dm.e("host settings: aboutus hook failed", t);
        }
    }

    /** 渲染净化页面：Column { NavBar("净化助手", onBack); 开关列表(宿主 SwitchCell) } */
    private static void renderPurifyScreen(ClassLoader loader, Object onBack, Object composer)
            throws Exception {
        Class<?> columnKt = XposedHelpers.findClass("androidx.compose.foundation.layout.ColumnKt", loader);
        Class<?> modifierClass = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Class<?> composerClass = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
        Class<?> function3 = XposedHelpers.findClass("kotlin.jvm.functions.Function3", loader);

        Object modifier = modifierClass.getField("Companion").get(null);
        modifier = callFillMaxSize(loader, modifier);
        modifier = callThemePageBackground(loader, modifier, composer);

        Class<?> arrangement = XposedHelpers.findClass("androidx.compose.foundation.layout.Arrangement", loader);
        Object top = arrangement.getMethod("getTop").invoke(arrangement.getField("INSTANCE").get(null));
        Class<?> alignmentClass = XposedHelpers.findClass("androidx.compose.ui.Alignment", loader);
        Object alignmentCompanion = alignmentClass.getField("Companion").get(null);
        Object start = XposedHelpers.findClass("androidx.compose.ui.Alignment$Companion", loader)
                .getMethod("getStart").invoke(alignmentCompanion);

        final Object finalOnBack = onBack;
        Object content = Proxy.newProxyInstance(function3.getClassLoader(), new Class<?>[]{function3},
                (proxy, method, args) -> {
                    if ("invoke".equals(method.getName()) && args != null && args.length >= 2) {
                        try {
                            drawNavBar(loader, "净化助手", finalOnBack, args[1]);
                            drawSwitchList(loader, args[0], args[1]);
                        } catch (Throwable t) {
                            Dm.e("host settings: draw purify content failed", t);
                        }
                    }
                    return kotlinUnit(loader);
                });

        Method column = columnKt.getMethod("Column", modifierClass,
                XposedHelpers.findClass("androidx.compose.foundation.layout.Arrangement$Vertical", loader),
                XposedHelpers.findClass("androidx.compose.ui.Alignment$Horizontal", loader),
                function3, composerClass, int.class, int.class);
        column.invoke(null, modifier, top, start, content, composer, 0, 0);
    }

    private static void drawNavBar(ClassLoader loader, String title, Object onBack, Object composer)
            throws Exception {
        Class<?> function0 = XposedHelpers.findClass("kotlin.jvm.functions.Function0", loader);
        Object back;
        if (onBack != null) {
            final Object f = onBack;
            back = Proxy.newProxyInstance(function0.getClassLoader(), new Class<?>[]{function0},
                    (proxy, method, args) -> {
                        if ("invoke".equals(method.getName())) {
                            // 关键：不能在导航动画开始前就复位 purifyMode。
                            // 否则返回途中页面会重新组合，AboutUsScreen hook 放行，
                            // 用户会看到一瞬间的原「关于我们」页面。
                            // 这里先触发导航，等页面真正离开后再复位。
                            try {
                                Method inv = f.getClass().getMethod("invoke");
                                inv.invoke(f);
                            } catch (Throwable ignored) { }
                            schedulePurifyModeReset();
                            return kotlinUnit(loader);
                        }
                        return proxyObjectMethod(proxy, method, args, "PurifyBack");
                    });
        } else {
            back = null;
        }
        Class<?> modifier = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Class<?> composerClass = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
        Class<?> titleBar = XposedHelpers.findClass(
                "com.yy.myuko.shared.presentation.widget.TitleBarKt", loader);
        Method navBar = titleBar.getMethod("NavBar", String.class, function0, modifier,
                XposedHelpers.findClass("kotlin.jvm.functions.Function2", loader),
                composerClass, int.class, int.class);
        navBar.invoke(null, title, back, null, null, composer, 0x6, 0xc);
    }

    private static void drawSwitchList(ClassLoader loader, Object parentScope, Object composer) throws Exception {
        Class<?> function3 = XposedHelpers.findClass("kotlin.jvm.functions.Function3", loader);
        Class<?> modifierClass = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Class<?> composerClass = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);

        // 全部交给宿主 Compose 组件绘制：SwitchCell 自带卡片底色、紧凑开关和主题文字色。
        // 这里不读取、不写死任何颜色，深浅主题由 CompositionLocal 自然驱动。
        Class<?> themeClass = XposedHelpers.findClass(
                "com.yy.myuko.core.ui.foundation.theme.MyukoTheme", loader);
        Object theme = themeClass.getField("INSTANCE").get(null);
        Object paddings = themeClass.getMethod("getPaddings", composerClass, int.class)
                .invoke(theme, composer, 0);
        float large = (float) paddings.getClass().getMethod("getLarge-D9Ej5fM").invoke(paddings);
        float medium = (float) paddings.getClass().getMethod("getMedium-D9Ej5fM").invoke(paddings);

        Object modifier = modifierClass.getField("Companion").get(null);
        modifier = XposedHelpers.findClass("androidx.compose.foundation.layout.ColumnScope", loader)
                .getMethod("weight", modifierClass, float.class, boolean.class)
                .invoke(parentScope, modifier, 1.0f, true);

        Class<?> scrollKt = XposedHelpers.findClass("androidx.compose.foundation.ScrollKt", loader);
        Object scrollState = scrollKt.getMethod("rememberScrollState", int.class,
                composerClass, int.class, int.class).invoke(null, 0, composer, 0, 0);
        Class<?> scrollStateClass = XposedHelpers.findClass(
                "androidx.compose.foundation.ScrollState", loader);
        Class<?> flingClass = XposedHelpers.findClass(
                "androidx.compose.foundation.gestures.FlingBehavior", loader);
        modifier = scrollKt.getMethod("verticalScroll", modifierClass, scrollStateClass,
                boolean.class, flingClass, boolean.class)
                .invoke(null, modifier, scrollState, true, null, false);
        modifier = XposedHelpers.findClass("androidx.compose.foundation.layout.PaddingKt", loader)
                .getMethod("padding-3ABfNKs", modifierClass, float.class)
                .invoke(null, modifier, large);

        Class<?> arrangementClass = XposedHelpers.findClass(
                "androidx.compose.foundation.layout.Arrangement", loader);
        Object arrangementInstance = arrangementClass.getField("INSTANCE").get(null);
        Object spacedLarge = arrangementClass.getMethod("spacedBy-0680j_4", float.class)
                .invoke(arrangementInstance, large);
        // 组内行间距必须为 0：SwitchCell 每行自带 bgColorContainer 底色，
        // 一旦有间距，每行就变成一张独立的小卡；间距归零后相邻行紧贴，
        // 视觉上连成宿主设置页那种一整张卡片。
        Object spacedNone = arrangementClass.getMethod("spacedBy-0680j_4", float.class)
                .invoke(arrangementInstance, 0f);
        Class<?> alignmentClass = XposedHelpers.findClass("androidx.compose.ui.Alignment", loader);
        Object start = XposedHelpers.findClass("androidx.compose.ui.Alignment$Companion", loader)
                .getMethod("getStart").invoke(alignmentClass.getField("Companion").get(null));

        Object groupsContent = Proxy.newProxyInstance(function3.getClassLoader(), new Class<?>[]{function3},
                (proxy, method, args) -> {
                    if (!"invoke".equals(method.getName()) || args == null || args.length < 2)
                        return proxyObjectMethod(proxy, method, args, "PurifyGroups");
                    drawPurifyGroups(loader, function3, composerClass, modifierClass,
                            spacedNone, start, args[1]);
                    return kotlinUnit(loader);
                });
        Class<?> columnKt = XposedHelpers.findClass("androidx.compose.foundation.layout.ColumnKt", loader);
        Method column = columnKt.getMethod("Column", modifierClass,
                XposedHelpers.findClass("androidx.compose.foundation.layout.Arrangement$Vertical", loader),
                XposedHelpers.findClass("androidx.compose.ui.Alignment$Horizontal", loader),
                function3, composerClass, int.class, int.class);
        column.invoke(null, modifier, spacedLarge, start, groupsContent, composer, 0, 0);
    }

    /** 每个分组一个宿主 Column，组内用宿主 SwitchCell 逐行渲染。 */
    private static void drawPurifyGroups(ClassLoader loader, Class<?> function3, Class<?> composerClass,
                                         Class<?> modifierClass, Object spacedNone, Object start,
                                         Object composer) throws Exception {
        Class<?> function1 = XposedHelpers.findClass("kotlin.jvm.functions.Function1", loader);
        Class<?> darkModeKt = XposedHelpers.findClass(DARK_MODE_KT, loader);
        Method switchCell = null;
        for (Method m : darkModeKt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("SwitchCell".equals(m.getName()) && p.length == 8 && p[0] == String.class
                    && p[1] == String.class && p[2] == boolean.class && p[3] == boolean.class
                    && function1.isAssignableFrom(p[4]) && p[5].isAssignableFrom(composerClass)
                    && p[6] == int.class && p[7] == int.class) { switchCell = m; break; }
        }
        if (switchCell == null) throw new NoSuchMethodException("SwitchCell");
        switchCell.setAccessible(true);
        final Method hostSwitchCell = switchCell;

        // 用宿主自己的 SettingSection 承载分组：它负责渲染标题（bodySmall +
        // textAndIconColorAverage）和卡片容器（bgColorContainer + 圆角裁剪），
        // 这样分类样式与宿主设置页完全一致，不用我们画任何颜色。
        Class<?> settingKt = XposedHelpers.findClass(SETTINGS_KT, loader);
        Method settingSection = null;
        for (Method m : settingKt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("SettingSection".equals(m.getName()) && p.length == 4 && p[0] == String.class
                    && function3.isAssignableFrom(p[1]) && p[2].isAssignableFrom(composerClass)
                    && p[3] == int.class) { settingSection = m; break; }
        }
        if (settingSection == null) throw new NoSuchMethodException("SettingSection");
        settingSection.setAccessible(true);
        final Method hostSection = settingSection;

        String[] titles = {"广告", "检测", "净化", "任务", "其他"};
        String[][][] groups = {
                {{"reward", "秒发奖"}, {"interstitial", "插屏秒发奖"}, {"smooth", "干掉广告遮罩"}},
                {{"guard", "关掉加固和检测"}},
                {{"splashEnabled", "跳过启动页广告"}, {"skipFirstLaunch", "第一次打开也跳过"},
                        {"hideContinueWatching", "隐藏「继续观看」"}, {"hideVipRedeem", "隐藏「免费兑换」"},
                        {"hideVipBanner", "隐藏「SVIP 尊享」"}, {"hideTaskTab", "去掉「任务」入口"},
                        {"hideWelfarePromo", "隐藏「升级会员」"}, {"hideMePromo", "隐藏会员推广"},
                        {"hideEpisodePromo", "隐藏两个会员横幅"}},
                {{"autoSignIn", "自动签到"}, {"autoWatch", "自动看视频"}},
                {{"blockTinker", "阻止热更新补丁"}, {"blockUpdate", "不检查更新"}, {"toast", "提示"}}
        };
        for (int gi = 0; gi < groups.length; gi++) {
            final String[][] items = groups[gi];
            Object groupContent = Proxy.newProxyInstance(function3.getClassLoader(), new Class<?>[]{function3},
                    (proxy, method, args) -> {
                        if (!"invoke".equals(method.getName()) || args == null || args.length < 2)
                            return proxyObjectMethod(proxy, method, args, "PurifyGroup");
                        Object rowComposer = args[1];
                        // 组内所有行共用外层 SettingSection 的卡片背景：
                        // 抑制每行自带的 bgColorContainer，避免出现独立圆角小卡。
                        ROW_BG_SUPPRESSED.set(Boolean.TRUE);
                        try {
                            for (int ri = 0; ri < items.length; ri++) {
                                final String key = items[ri][0];
                                String title = items[ri][1];
                                // guard 已强制开启（GuardOff 恒为 true，不受配置影响）：
                                // UI 上固定显示"开启"，并置为禁用态（灰色、不可点），
                                // 避免用户误以为能关掉它。
                                final boolean forced = "guard".equals(key);
                                if (!forced) {
                                    Object state = getComposeSwitchState(loader, key);
                                    boolean checked = Boolean.TRUE.equals(
                                            state.getClass().getMethod("getValue").invoke(state));
                                    Object callback = Proxy.newProxyInstance(function1.getClassLoader(),
                                            new Class<?>[]{function1}, (p, m, a) -> {
                                                if ("invoke".equals(m.getName()) && a != null && a.length > 0) {
                                                    boolean value = Boolean.TRUE.equals(a[0]);
                                                    state.getClass().getMethod("setValue", Object.class)
                                                            .invoke(state, Boolean.valueOf(value));
                                                    savePurifyState(key, value);
                                                }
                                                return "invoke".equals(m.getName()) ? kotlinUnit(loader)
                                                        : proxyObjectMethod(p, m, a, "PurifyToggle-" + key);
                                            });
                                    // p2=checked, p3=enabled(true 可点)
                                    hostSwitchCell.invoke(null, title, null, checked, true,
                                            callback, rowComposer, 0, 0);
                                } else {
                                    // 强制开启 + 禁用：checked=true 且 enabled=false
                                    Object noop = Proxy.newProxyInstance(function1.getClassLoader(),
                                            new Class<?>[]{function1}, (p, m, a) ->
                                                    "invoke".equals(m.getName()) ? kotlinUnit(loader)
                                                            : proxyObjectMethod(p, m, a, "PurifyGuardNoop"));
                                    hostSwitchCell.invoke(null, title, null, true, false,
                                            noop, rowComposer, 0, 0);
                                }
                                // 非末行插入宿主分割线，形成连续列表
                                if (ri < items.length - 1) {
                                    invokeHostDivider(loader, composerClass, rowComposer);
                                }
                            }
                        } finally {
                            ROW_BG_SUPPRESSED.set(Boolean.FALSE);
                        }
                        return kotlinUnit(loader);
                    });
            hostSection.invoke(null, titles[gi], groupContent, composer, 0);
        }

        drawSelfCheckSection(loader,
                XposedHelpers.findClass("kotlin.jvm.functions.Function0", loader),
                function3, composerClass, composer);
    }

    /** 自检分区里展示的 hook（key 与 HookKit 上报的一致）。 */
    private static final String[][] SELF_CHECK_ITEMS = {
            {"splash", "启动页跳过"},
            {"reward", "秒发奖"},
            {"overlay", "广告遮罩"},
            {"taskTab", "任务入口"},
            {"welfare", "自动任务(VM)"},
            {"welfareScreen", "自动任务(页)"},
            {"update", "更新检查"},
            {"tinker", "热更新拦截"},
            {"tinkerTryLoad", "补丁加载"},
            {"tinkerLegal", "补丁合法性"},
            {"hotplug", "热插拔"},
            {"hotplugLocal", "本地补丁"},
            {"hotplugRescue", "补丁救援"},
            {"hotplugUpdate", "补丁更新"},
            {"clean", "首页清理"},
            {"hideVipBanner", "会员横幅"},
            {"hideWelfarePromo", "任务页推广"},
            {"loginProbe", "登录探测"},
            {"loginReadback", "登录回读"},
    };

    /**
     * 渲染「自检」分区：自动汇总每个 hook 的注册 / 触发 / 失败三类状态。
     *
     * 状态口径（与 HookKit 一致）：
     *   未安装  —— 该 key 从未上报，说明安装流程没走到
     *   失败:xx —— 注册时抛错，带原因
     *   已注册  —— 挂上了但目标方法还没被调用
     *   已触发xN—— 目标方法真的被调用过 N 次（唯一算"生效"的证据）
     */
    private static void drawSelfCheckSection(ClassLoader loader, Class<?> function0,
                                             Class<?> function3, Class<?> composerClass,
                                             Object composer) throws Exception {
        Class<?> settingKt = XposedHelpers.findClass(SETTINGS_KT, loader);
        Method settingSection = null;
        Method settingCell = null;
        for (Method m : settingKt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("SettingSection".equals(m.getName()) && p.length == 4 && p[0] == String.class
                    && function3.isAssignableFrom(p[1]) && p[2].isAssignableFrom(composerClass)
                    && p[3] == int.class) { settingSection = m; }
            // SettingCell(String, String, boolean, boolean, Function0, Composer, int, int)
            // 注意第 5 参是 Function0（无参），不是 Function1 —— 传错会打断 Compose 分组配对。
            if ("SettingCell".equals(m.getName()) && p.length == 8 && p[0] == String.class
                    && p[1] == String.class && p[2] == boolean.class && p[3] == boolean.class
                    && function0.isAssignableFrom(p[4]) && p[5].isAssignableFrom(composerClass)
                    && p[6] == int.class && p[7] == int.class) { settingCell = m; }
        }
        if (settingSection == null) throw new NoSuchMethodException("SettingSection");
        if (settingCell == null) throw new NoSuchMethodException("SettingCell");
        settingSection.setAccessible(true);
        settingCell.setAccessible(true);
        final Method hostSection = settingSection;
        final Method hostCell = settingCell;

        Object noop = Proxy.newProxyInstance(function0.getClassLoader(),
                new Class<?>[]{function0}, (p, m, a) ->
                        "invoke".equals(m.getName()) ? kotlinUnit(loader)
                                : proxyObjectMethod(p, m, a, "PurifyNoop"));

        Object content = Proxy.newProxyInstance(function3.getClassLoader(),
                new Class<?>[]{function3}, (proxy, method, args) -> {
                    if (!"invoke".equals(method.getName()) || args == null || args.length < 2)
                        return proxyObjectMethod(proxy, method, args, "PurifySelfCheck");
                    Object rowComposer = args[1];
                    for (int i = 0; i < SELF_CHECK_ITEMS.length; i++) {
                        String key = SELF_CHECK_ITEMS[i][0];
                        String label = SELF_CHECK_ITEMS[i][1];
                        boolean last = i == SELF_CHECK_ITEMS.length - 1;
                        // SettingCell(title, value, showArrow=false, isLast, onClick, composer, 0, 0)
                        hostCell.invoke(null, label, hookState(key), false, last,
                                noop, rowComposer, 0, 0);
                    }
                    return kotlinUnit(loader);
                });
        hostSection.invoke(null, "自检 · Hook 状态", content, composer, 0);
    }

    /** 汇总单个 hook 的状态文案。 */
    private static String hookState(String key) {
        try {
            java.util.LinkedHashMap<String, Boolean> reg = HookStatus.snapshot();
            Boolean ok = reg.get(key);
            if (ok == null) return "未安装";
            if (!ok) {
                String why = HookStatus.failSnapshot().get(key);
                return why == null ? "失败" : "失败: " + why;
            }
            int n = HookKit.fireCount(key);
            if (n > 0) return "已触发 x" + n;
            return "已注册";
        } catch (Throwable t) {
            return "未知";
        }
    }

    private static void drawPurifySections(ClassLoader loader, Class<?> function1, Class<?> function3,
                                           Class<?> composerClass, Object composer) throws Exception {
        Class<?> settingKt = XposedHelpers.findClass(SETTINGS_KT, loader);
        Method settingSection = null;
        for (Method m : settingKt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("SettingSection".equals(m.getName()) && p.length == 4 && p[0] == String.class
                    && function3.isAssignableFrom(p[1]) && p[2].isAssignableFrom(composerClass)
                    && p[3] == int.class) { settingSection = m; break; }
        }
        if (settingSection == null) throw new NoSuchMethodException("SettingSection");
        settingSection.setAccessible(true);

        Class<?> darkModeKt = XposedHelpers.findClass(DARK_MODE_KT, loader);
        Method switchCell = null;
        for (Method m : darkModeKt.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("SwitchCell".equals(m.getName()) && p.length == 8 && p[0] == String.class
                    && p[1] == String.class && p[2] == boolean.class && p[3] == boolean.class
                    && function1.isAssignableFrom(p[4]) && p[5].isAssignableFrom(composerClass)
                    && p[6] == int.class && p[7] == int.class) { switchCell = m; break; }
        }
        if (switchCell == null) throw new NoSuchMethodException("SwitchCell");
        switchCell.setAccessible(true);
        final Method hostSwitchCell = switchCell;

        String[][][] groups = {
                {{"reward", "秒发奖"}, {"interstitial", "插屏秒发奖"}, {"smooth", "干掉广告遮罩"}},
                {{"guard", "关掉加固和检测"}},
                {{"splashEnabled", "跳过启动页广告"}, {"skipFirstLaunch", "第一次打开也跳过"},
                        {"hideContinueWatching", "隐藏「继续观看」"}, {"hideVipRedeem", "隐藏「免费兑换」"},
                        {"hideVipBanner", "隐藏「SVIP 尊享」"}, {"hideTaskTab", "去掉「任务」入口"},
                        {"hideWelfarePromo", "隐藏「升级会员」"}, {"hideMePromo", "隐藏会员推广"},
                        {"hideEpisodePromo", "隐藏两个会员横幅"}},
                {{"autoSignIn", "自动签到"}, {"autoWatch", "自动看视频"}},
                {{"blockTinker", "阻止热更新补丁"}, {"blockUpdate", "不检查更新"}, {"toast", "提示"}}
        };
        String[] sectionTitles = {"广告", "检测", "净化", "任务", "其他"};
        for (int gi = 0; gi < groups.length; gi++) {
            final String[][] items = groups[gi];
            Object sectionContent = Proxy.newProxyInstance(function3.getClassLoader(), new Class<?>[]{function3},
                    (proxy, method, args) -> {
                        if (!"invoke".equals(method.getName()) || args == null || args.length < 2)
                            return proxyObjectMethod(proxy, method, args, "PurifySectionContent");
                        Object rowComposer = args[1];
                        for (int ri = 0; ri < items.length; ri++) {
                            String key = items[ri][0];
                            String title = items[ri][1];
                            Object state = getComposeSwitchState(loader, key);
                            boolean checked = Boolean.TRUE.equals(
                                    state.getClass().getMethod("getValue").invoke(state));
                            Object callback = Proxy.newProxyInstance(function1.getClassLoader(),
                                    new Class<?>[]{function1}, (p, m, a) -> {
                                        if ("invoke".equals(m.getName()) && a != null && a.length > 0) {
                                            boolean value = Boolean.TRUE.equals(a[0]);
                                            state.getClass().getMethod("setValue", Object.class)
                                                    .invoke(state, Boolean.valueOf(value));
                                            savePurifyState(key, value);
                                        }
                                        return "invoke".equals(m.getName()) ? kotlinUnit(loader)
                                                : proxyObjectMethod(p, m, a, "PurifyToggle-" + key);
                                    });
                            hostSwitchCell.invoke(null, title, null, checked, true, callback, rowComposer, 0, 0);
                            if (ri < items.length - 1) invokeHostDivider(loader, composerClass, rowComposer);
                        }
                        return kotlinUnit(loader);
                    });
            settingSection.invoke(null, sectionTitles[gi], sectionContent, composer, 0);
        }
    }

    private static Object getComposeSwitchState(ClassLoader loader, String key) throws Exception {
        Object existing = COMPOSE_SWITCH_STATES.get(key);
        if (existing != null) return existing;
        boolean initial = Boolean.TRUE.equals(PURIFY_STATE.get(key));
        Class<?> stateKt = XposedHelpers.findClass("androidx.compose.runtime.SnapshotStateKt", loader);
        Object policy = stateKt.getMethod("structuralEqualityPolicy").invoke(null);
        Class<?> policyClass = XposedHelpers.findClass("androidx.compose.runtime.SnapshotMutationPolicy", loader);
        Object created = stateKt.getMethod("mutableStateOf", Object.class, policyClass)
                .invoke(null, Boolean.valueOf(initial), policy);
        Object raced = COMPOSE_SWITCH_STATES.putIfAbsent(key, created);
        return raced == null ? created : raced;
    }

    /**
     * 画宿主同款分割线。
     *
     * 完全照抄宿主 SettingCell 的实现（SettingScreenKt.smali）：
     *   Modifier.padding(horizontal = paddings.huge, vertical = 0)
     *   HorizontalDivider(thickness = 默认, color = colorScheme.componentStroke, flags = 2)
     *
     * flags = 2 表示「thickness 用默认值、color 显式传入」，
     * 颜色必须走宿主的 componentStroke，不能用 Material3 的 outlineVariant。
     */
    private static void invokeHostDivider(ClassLoader loader, Class<?> composerClass, Object composer)
            throws Exception {
        Class<?> themeClass = XposedHelpers.findClass(
                "com.yy.myuko.core.ui.foundation.theme.MyukoTheme", loader);
        Object theme = themeClass.getField("INSTANCE").get(null);

        // colorScheme.componentStroke —— 宿主分割线颜色
        Object scheme = themeClass.getMethod("getColorScheme", composerClass, int.class)
                .invoke(theme, composer, 0);
        long stroke = ((Long) scheme.getClass()
                .getMethod("getComponentStroke-0d7_KjU").invoke(scheme)).longValue();

        // paddings.huge —— 分割线左右内缩量
        Object paddings = themeClass.getMethod("getPaddings", composerClass, int.class)
                .invoke(theme, composer, 0);
        float huge = (float) paddings.getClass().getMethod("getHuge-D9Ej5fM").invoke(paddings);

        Class<?> modifierClass = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Object modifier = modifierClass.getField("Companion").get(null);
        // padding-qDBjuR0$default(modifier, horizontal, vertical, start, end, flags=0xe, obj)
        // flags 0xe 表示 start/vertical/end 取默认 0，只显式给 horizontal
        modifier = XposedHelpers.findClass("androidx.compose.foundation.layout.PaddingKt", loader)
                .getMethod("padding-qDBjuR0$default", modifierClass,
                        float.class, float.class, float.class, float.class, int.class, Object.class)
                .invoke(null, modifier, huge, 0f, 0f, 0f, 0xe, null);

        Class<?> dividerKt = XposedHelpers.findClass("androidx.compose.material3.DividerKt", loader);
        Method divider = dividerKt.getMethod("HorizontalDivider-9IZ8Weo", modifierClass,
                float.class, long.class, composerClass, int.class, int.class);
        // thickness=0（默认）, color=componentStroke, flags=2（仅 color 显式）
        divider.invoke(null, modifier, 0.0f, stroke, composer, 0, 2);
    }

    /** 从宿主 Compose LocalActualDarkMode 读取已解析的亮/暗模式。 */
    private static boolean readActualHostDarkMode(ClassLoader loader, Object composer) {
        try {
            Class<?> darkModeKt = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.theme.DarkModeKt", loader);
            Object local = darkModeKt.getMethod("getLocalActualDarkMode").invoke(null);
            Class<?> compositionLocal = XposedHelpers.findClass(
                    "androidx.compose.runtime.CompositionLocal", loader);
            Class<?> composerClass = XposedHelpers.findClass(
                    "androidx.compose.runtime.Composer", loader);
            Object actual = composerClass.getMethod("consume", compositionLocal)
                    .invoke(composer, local);
            if (actual != null) {
                boolean dark = "Dark".equals(String.valueOf(actual));
                Dm.log("host theme mode LocalActualDarkMode=" + actual);
                return dark;
            }
        } catch (Throwable t) {
            Dm.log("host theme mode local failed=" + t.getClass().getSimpleName());
        }
        Activity activity = resumedActivity;
        if (activity != null) {
            int night = activity.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
            boolean dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            Dm.log("host theme mode configuration=" + (dark ? "Dark" : "Light"));
            return dark;
        }
        Dm.log("host theme mode fallback=Light");
        return false;
    }

    /** 从宿主 Compose 主题读取颜色。palette[6] 是宿主已解析的暗色标记。 */
    private static int[] readHostPalette(ClassLoader loader, Object composer) {
        boolean dark = readActualHostDarkMode(loader, composer);
        int[] palette = dark
                ? new int[]{0xff242424, 0xff1c1c1c, 0xfff0f0f0, 0xff5e9cff, 0x26ffffff, 0xffaaaaaa, 1}
                : new int[]{0xfff4f4f5, 0xffffffff, 0xff202124, 0xff168bd2, 0x26000000, 0xff66666a, 0};
        try {
            Class<?> composerClass = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
            Class<?> themeClass = XposedHelpers.findClass(
                    "com.yy.myuko.core.ui.foundation.theme.MyukoTheme", loader);
            Object theme = themeClass.getField("INSTANCE").get(null);
            Object scheme = themeClass.getMethod("getColorScheme", composerClass, int.class)
                    .invoke(theme, composer, 0);
            Class<?> colorKt = XposedHelpers.findClass("androidx.compose.ui.graphics.ColorKt", loader);
            Method toArgb = colorKt.getMethod("toArgb-8_81llA", long.class);
            String[] getters = {
                    "getBgColorSecondaryPage-0d7_KjU",
                    "getBgColorContainer-0d7_KjU",
                    "getTextAndIconColorPrimary-0d7_KjU",
                    "getBrandColor-0d7_KjU",
                    "getComponentStroke-0d7_KjU",
                    "getTextAndIconColorSecondary-0d7_KjU"
            };
            for (int i = 0; i < getters.length; i++) {
                try {
                    long c = ((Long) scheme.getClass().getMethod(getters[i]).invoke(scheme)).longValue();
                    palette[i] = ((Integer) toArgb.invoke(null, c)).intValue();
                } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            Dm.log("host settings: palette fallback " + t.getClass().getSimpleName());
        }
        // 保留宿主 Color 的原始 alpha。页面背景由 Compose Modifier 按宿主方式绘制；
        // 卡片、文字和分割线的 alpha 由原生 View 正常合成到透明 Compose 背景上。
        return palette;
    }

    private static Object callThemePageBackground(ClassLoader loader, Object modifier, Object composer)
            throws Exception {
        Class<?> composerClass = XposedHelpers.findClass("androidx.compose.runtime.Composer", loader);
        Class<?> themeClass = XposedHelpers.findClass(
                "com.yy.myuko.core.ui.foundation.theme.MyukoTheme", loader);
        Object theme = themeClass.getField("INSTANCE").get(null);
        Object scheme = themeClass.getMethod("getColorScheme", composerClass, int.class)
                .invoke(theme, composer, 0);
        long pageColor = ((Long) scheme.getClass()
                .getMethod("getBgColorSecondaryPage-0d7_KjU").invoke(scheme)).longValue();
        Class<?> backgroundKt = XposedHelpers.findClass(
                "androidx.compose.foundation.BackgroundKt", loader);
        Class<?> modifierClass = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Class<?> shapeClass = XposedHelpers.findClass("androidx.compose.ui.graphics.Shape", loader);
        Method background = backgroundKt.getDeclaredMethod(
                "background-bw27NRU$default", modifierClass, long.class, shapeClass,
                int.class, Object.class);
        background.setAccessible(true);
        return background.invoke(null, modifier, pageColor, null, 2, null);
    }

    private static final String[][] PURIFY_ITEMS = {
            {"reward", "秒发奖"}, {"interstitial", "插屏秒发奖"}, {"smooth", "干掉广告遮罩"},
            {"guard", "关掉加固和检测"},
            {"splashEnabled", "跳过启动页广告"}, {"skipFirstLaunch", "第一次打开也跳过"},
            {"hideContinueWatching", "隐藏「继续观看」"}, {"hideVipRedeem", "隐藏「免费兑换」"},
            {"hideVipBanner", "隐藏「SVIP 尊享」"}, {"hideTaskTab", "去掉「任务」入口"},
            {"hideWelfarePromo", "隐藏「升级会员」"}, {"hideMePromo", "隐藏会员推广"},
            {"hideEpisodePromo", "隐藏两个会员横幅"},
            {"autoSignIn", "自动签到"}, {"autoWatch", "自动看视频"},
            {"blockTinker", "阻止热更新补丁"}, {"blockUpdate", "不检查更新"}, {"toast", "提示"},
    };

    private static Object callFillMaxSize(ClassLoader loader, Object modifier) throws Exception {
        Class<?> modifierClass = XposedHelpers.findClass("androidx.compose.ui.Modifier", loader);
        Class<?> sizeKt = XposedHelpers.findClass("androidx.compose.foundation.layout.SizeKt", loader);
        Method method = sizeKt.getDeclaredMethod("fillMaxSize$default", modifierClass,
                float.class, int.class, Object.class);
        method.setAccessible(true);
        return method.invoke(null, modifier, 0.0f, 1, null);
    }

    // ------------------------------------------------------------ 工具

    private static Object kotlinUnit(ClassLoader loader) throws Exception {
        return XposedHelpers.findClass("kotlin.Unit", loader).getField("INSTANCE").get(null);
    }

    private static Object proxyObjectMethod(Object proxy, Method method, Object[] args, String label) {
        if ("toString".equals(method.getName())) return label;
        if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
        if ("equals".equals(method.getName())) return proxy == (args == null ? null : args[0]);
        return null;
    }
}
