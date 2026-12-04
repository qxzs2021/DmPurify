package com.musy.dmpurify;

import java.io.File;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import com.musy.dmpurify.core.ConfigCheck;
import com.musy.dmpurify.core.ConfigKeys;
import com.musy.dmpurify.core.ConfigStore;
import com.musy.dmpurify.core.XLog;

/**
 * 配置文件门面 —— 对外只暴露少量方法，内部全部委派给 core 包。
 *
 * 真实实现：
 *   ConfigStore  宿主私有文件读写 + JSON + 旧版配置迁移 + 原子写 + 回读校验
 *   ConfigCheck  体检（存在/可读/损坏/缺键/垃圾键）
 *   ConfigKeys   键清单（唯一权威）
 *
 * 本类只保留：路径常量、开关读写、开关切换、默认值创建。
 *
 * 默认值创建的铁律：
 *   **只在确认文件真的不存在时才创建**。
 *   读不到 ≠ 不存在。用 loadAll()==null 当判据会把用户配置抹掉 ——
 *   这是导致"所有人所有功能同时失效"的历史事故，绝不能再犯。
 */
public final class FileCfg {

    private static final String TAG = "FileCfg";

    // 路径（对外兼容旧代码）——配置真身已迁到宿主私有目录，不再暴露公共存储路径。
    public static final String PRIMARY_DIR = "(host-private-files)";
    public static final String PATH = "(host-private)/dmpurify_config.json";
    static final String LEGACY_DIR = "(host-private-files)";
    static final String LEGACY_FILE = "(host-private)/anime-republic-config.json";

    // 体检状态常量转发
    public static final int STATE_OK = ConfigCheck.OK;
    public static final int STATE_MISSING = ConfigCheck.MISSING;
    public static final int STATE_UNREADABLE = ConfigCheck.UNREADABLE;
    public static final int STATE_CORRUPT = ConfigCheck.CORRUPT;
    public static final int STATE_INCOMPLETE = ConfigCheck.INCOMPLETE;
    public static final int STATE_JUNK = ConfigCheck.JUNK;

    // 键清单转发
    public static final String[] ALL_KEYS = ConfigKeys.ALL;
    static final String[] LEGACY_KEYS = ConfigKeys.LEGACY;
    static final String[] EXTRA_KEYS = ConfigKeys.EXTRA;

    private FileCfg() {
    }

    // ------------------------------------------------------------ 读

    static boolean isAllowedKey(String k) {
        return ConfigKeys.isKnown(k);
    }

    public static void refreshCache() {
        ConfigStore.invalidate();
    }

    static String read(String key) {
        return ConfigStore.read(key);
    }

    public static Map<String, String> loadAll() {
        return ConfigStore.loadAll();
    }

    static String parseFlatJson(String body, Map<String, String> out) {
        ConfigStore.parseJson(body, out);
        return body;
    }

    // ------------------------------------------------------------ 写

    static boolean writeAll(Map<String, String> kv) {
        // 只写已知键，丢弃垃圾键
        Map<String, String> clean = new LinkedHashMap<String, String>();
        for (Map.Entry<String, String> e : kv.entrySet()) {
            if (ConfigKeys.isKnown(e.getKey())) {
                clean.put(e.getKey(), e.getValue());
            }
        }
        return ConfigStore.writeAll(clean);
    }

    /** 切换单个开关；由 ConfigStore 在一次读改写事务内串行处理。 */
    static boolean toggle(String key, boolean val) {
        boolean ok = ConfigStore.updateBoolean(key, val);
        XLog.i(TAG, "toggle " + key + "=" + val + " -> " + ok);
        return ok;
    }

    static boolean bool(String key, boolean def) {
        return Cfg.bool(key, def);
    }

    static String defaultText(String key) {
        return ConfigKeys.defaultOf(key);
    }

    static String boolText(String v) {
        return ("true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v))
                ? "true" : "false";
    }

    // ------------------------------------------------------------ 体检

    public static ConfigCheck.Result checkResult() {
        return ConfigCheck.run();
    }

    /** 对外兼容：返回旧的 Check 结构。 */
    public static Check check() {
        ConfigCheck.Result r = ConfigCheck.run();
        return new Check(r.state, r.path, r.keyCount, r.detail, r.missing);
    }

    public static final class Check {
        public int state;
        public String path;
        public int keyCount;
        public String detail;
        public java.util.List<String> missing;

        public Check(int state, String path, int keyCount, String detail) {
            this(state, path, keyCount, detail, null);
        }

        public Check(int state, String path, int keyCount, String detail,
                     java.util.List<String> missing) {
            this.state = state;
            this.path = path;
            this.keyCount = keyCount;
            this.detail = detail;
            this.missing = missing;
        }
    }

    // ------------------------------------------------------------ 存在性 & 创建

    /** 任何候选位置是否存在配置文件（用于判断"不存在"还是"读不到"）。 */
    public static boolean configFileExistsAnywhere() {
        try {
            return ConfigStore.hasLocalConfig();
        } catch (Throwable t) {
            return true; // 检查异常时采取保守策略，绝不覆盖可能存在的配置。
        }
    }

    /** 只在读到合法内容后备份并补缺项；损坏/不可读原文件绝不覆盖。 */
    public static boolean repairMissingKeysWithBackup() {
        Map<String, String> existing = ConfigStore.loadAll();
        boolean exists = configFileExistsAnywhere();
        if (exists && existing == null) {
            XLog.e(TAG, "修复中止：配置存在但读不到或已损坏，原文件保留");
            return false;
        }
        if (existing == null) existing = new HashMap<String, String>();
        boolean needsRepair = existing.isEmpty();
        for (String key : ConfigKeys.ALL) {
            if (!existing.containsKey(key)) {
                existing.put(key, ConfigKeys.defaultOf(key));
                needsRepair = true;
            }
        }
        if (!existing.containsKey("watchFactor")) {
            existing.put("watchFactor", "30");
            needsRepair = true;
        }
        if (!needsRepair) return true;
        if (exists && !ConfigStore.backupCurrentConfig()) {
            XLog.e(TAG, "修复中止：无法写入配置备份");
            return false;
        }
        boolean ok = ConfigStore.writeAll(existing);
        XLog.i(TAG, "补齐缺失配置项 -> " + ok);
        return ok;
    }

    /** App 端确保配置存在：**只在真的不存在（或内容为空）时才创建**。 */
    public static void ensureDefaultOnAppSide() {
        Map<String, String> current = ConfigStore.loadAll();
        // 空 map ≠ 读不到。MMKV 首次初始化后就是空 map，
        // 若只判 null，默认配置永远不会写入，所有开关都读成 false。
        if (current != null && !current.isEmpty()) {
            XLog.i(TAG, "配置已存在，跳过创建（不覆盖）");
            return;
        }
        // 只看宿主私有配置真身是否存在且可读；外置公共目录的旧文件一律不参与，
        // 否则寄生 LSP 下外置文件 uid 不符会误判"配置存在但不可读"，导致默认配置永不创建。
        if (current == null && ConfigStore.hasReadableStoreFile()) {
            XLog.w(TAG, "私有配置存在但不可读，保留原文件且跳过默认创建");
            return;
        }
        Map<String, String> d = new HashMap<String, String>();
        for (String k : ConfigKeys.ALL) {
            d.put(k, ConfigKeys.defaultOf(k));
        }
        d.put("watchFactor", "30");
        boolean ok = ConfigStore.writeAll(d);
        XLog.i(TAG, "创建默认配置: " + ok);
    }

    /** 从文件同步（读不到时不写）。 */
    public static Map<String, String> syncFromFile() {
        Map<String, String> m = ConfigStore.loadAll();
        if (m == null) {
            XLog.w(TAG, "syncFromFile 跳过写入（读不到现有配置）");
            return null;
        }
        return m;
    }

    /** 旧路径迁移：只读宿主私有目录下的旧文件，公共存储路径不再参与。 */
    static boolean migrateLegacyIfNeeded() {
        java.io.File hostDir = ConfigStore.privateDir();
        if (hostDir == null) return false;
        File old = new File(hostDir, "anime-republic-config.json");
        if (!old.exists()) {
            return false;
        }
        File target = new File(hostDir, "dmpurify_config.json");
        if (target.exists()) {
            return false;  // 新位置已有，不动
        }
        Map<String, String> m = ConfigStore.loadAll();
        if (m == null || m.isEmpty()) {
            return false;
        }
        boolean ok = ConfigStore.writeAll(m);
        XLog.i(TAG, "旧配置迁移: " + ok);
        return ok;
    }

    static String target() {
        return ConfigStore.activeConfigPath();
    }
}
