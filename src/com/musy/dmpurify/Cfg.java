package com.musy.dmpurify;

/**
 * 配置只由宿主主进程内的 ConfigStore 读取；旧共享 config.json 仅在宿主启动时迁入私有目录。
 * 缺失键按调用方传入的默认值处理。
 *
 * 已弃用的通道（全部移除）：
 *  - 广播 PULL/PUT（ConfigHost）—— 依赖模块进程存活、易丢；
 *  - app 私有 sp（dmpurify-cfg）—— 跨进程不可靠 + config.json 已可读；
 *  - XSharedPreferences —— ColorOS SELinux 拦死。
 *
 * 键名与默认值保持与宿主设置页同步；各 hook 通过 ConfigStore 读取同一宿主私有文件。
 * 默认全关：各调用方传 def=false。
 */
final class Cfg {

    private Cfg() {
    }

    /** 读一个字符串配置；未设置/读不到返回 null（调用方用默认值兜底）。 */
    static String get(String key, String def) {
        String v = FileCfg.read(key);
        if (v != null) {
            return v;
        }
        return def;
    }

    static boolean bool(String key, boolean def) {
        return getBool(key, def);
    }

    static boolean getBool(String key, boolean def) {
        String v = get(key, null);
        if (v == null || v.length() == 0) {
            return def;
        }
        return "true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v);
    }

    static long getLong(String key, long def) {
        String v = get(key, null);
        if (v == null || v.length() == 0) {
            return def;
        }
        try {
            return Long.parseLong(v);
        } catch (Throwable t) {
            return def;
        }
    }
}