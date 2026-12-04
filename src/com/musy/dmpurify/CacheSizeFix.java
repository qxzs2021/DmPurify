package com.musy.dmpurify;

import java.io.File;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;

/**
 * 修复宿主设置页「清除缓存」显示假数值的问题。
 *
 * 宿主原始行为（smali 已核实）：
 *   - SettingViewModel.<init> 把 cacheSize 初始化为写死的 "128.5MB"
 *     （全包唯一一处 "128.5MB"，是占位常量，不是真实统计）；
 *   - confirmClearCache() 会 copy 出新的 SettingUiState 并把 cacheSize 设成 "0KB"，
 *     但**不会真的删除任何文件**，所以下次进页面又回到占位值，数字与磁盘无关。
 *
 * 因此本类只做两件事，且**不覆盖宿主自己的状态机**：
 *   1) confirmClearCache() 之前，真正删除缓存文件（宿主随后会把 UI 设成 "0KB"，正好一致）；
 *   2) getCacheSize() 只在宿主返回占位常量 "128.5MB" 时替换为真实统计值，
 *      其他情况（例如宿主已设成 "0KB"）一律放行，避免把清理结果覆盖回非零。
 *
 * 只操作宿主私有缓存目录，不需要存储权限。
 */
final class CacheSizeFix {

    private static final String UI_STATE =
            "com.yy.myuko.shared.presentation.screen.setting.SettingUiState";
    private static final String VIEW_MODEL =
            "com.yy.myuko.shared.presentation.screen.setting.SettingViewModel";

    /** 宿主写死的占位值；只有等于它时才认为是"假数据"。 */
    private static final String PLACEHOLDER = "128.5MB";

    private static volatile boolean installed;

    private CacheSizeFix() {
    }

    static void install(ClassLoader cl) {
        if (cl == null || installed) return;
        installed = true;

        try {
            XposedHelpers.findAndHookMethod(UI_STATE, cl, "getCacheSize",
                    new XC_MethodHook() {
                        @Override protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object result = param.getResult();
                                // 只替换占位常量，尊重宿主自己写入的值（含清理后的 "0KB"）
                                if (result == null || !PLACEHOLDER.equals(String.valueOf(result))) {
                                    return;
                                }
                                param.setResult(formatSize(cacheBytes()));
                            } catch (Throwable t) {
                                // 统计失败就放行宿主原值，绝不让设置页崩
                                Dm.log("cache: 统计失败 " + t.getClass().getSimpleName());
                            }
                        }
                    });
            Dm.log("cache: getCacheSize hooked (placeholder=" + PLACEHOLDER + ")");
        } catch (Throwable t) {
            Dm.e("cache: hook getCacheSize failed", t);
        }

        try {
            XposedHelpers.findAndHookMethod(VIEW_MODEL, cl, "confirmClearCache",
                    new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                long freed = clearCache();
                                Dm.log("cache: 已清理 " + formatSize(freed)
                                        + "，剩余 " + formatSize(cacheBytes()));
                            } catch (Throwable t) {
                                Dm.e("cache: 清理失败", t);
                            }
                        }
                    });
            Dm.log("cache: confirmClearCache hooked");
        } catch (Throwable t) {
            Dm.e("cache: hook confirmClearCache failed", t);
        }
    }

    // ------------------------------------------------------------ 统计

    private static long cacheBytes() {
        long total = 0;
        for (File dir : cacheDirs()) {
            total += sizeOf(dir);
        }
        return total;
    }

    private static File[] cacheDirs() {
        android.content.Context ctx = context();
        if (ctx == null) return new File[0];
        return new File[]{ctx.getCacheDir(), ctx.getExternalCacheDir()};
    }

    private static long sizeOf(File file) {
        if (file == null || !file.exists()) return 0;
        if (file.isFile()) return file.length();
        long sum = 0;
        File[] children = file.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            sum += sizeOf(child);
        }
        return sum;
    }

    // ------------------------------------------------------------ 清理

    private static long clearCache() {
        long freed = 0;
        for (File dir : cacheDirs()) {
            if (dir == null || !dir.isDirectory()) continue;
            File[] children = dir.listFiles();
            if (children == null) continue;
            for (File child : children) {
                freed += sizeOf(child);
                deleteTree(child);
            }
        }
        return freed;
    }

    private static void deleteTree(File file) {
        if (file == null) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteTree(child);
                }
            }
        }
        // 删不掉（被占用/权限）就跳过，不抛异常打断流程
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    // ------------------------------------------------------------ 格式化

    private static String formatSize(long bytes) {
        if (bytes <= 0) return "0KB";
        double kb = bytes / 1024.0;
        if (kb < 1024) {
            return String.format(java.util.Locale.US, "%.1fKB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024) {
            return String.format(java.util.Locale.US, "%.1fMB", mb);
        }
        return String.format(java.util.Locale.US, "%.2fGB", mb / 1024.0);
    }

    // ------------------------------------------------------------ Context

    private static android.content.Context context() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            java.lang.reflect.Method m = at.getMethod("currentApplication");
            m.setAccessible(true);
            return (android.content.Context) m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
