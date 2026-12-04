package com.musy.dmpurify.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * 配置存储层 —— 配置仅由宿主主进程读写宿主 filesDir 中的私有文件。
 * 配置只落宿主 private filesDir，公共存储/MediaStore 一律不参与。
 *
 * 安全铁律（踩过坑，别改）：
 *   1) 读不到 ≠ 配置不存在。临时读失败时**绝不能**用默认值覆盖，
 *      否则"所有人所有功能同时失效"。
 *   2) 写入用临时文件 + rename 原子替换，避免并发写坏文件。
 *   3) 写后必须回读校验，内容不符按失败处理。
 */
public final class ConfigStore {

    private static final String TAG = "CfgStore";
    private static final String HOST_PACKAGE = "com.sdmnfowa.soad.p1";

    /** 读缓存：避免 0.5 秒内反复读盘（hook 调用频繁） */
    /**
     * 读缓存已改为不可变快照（见 SNAPSHOT）：hook 多线程并发读同一 volatile 引用，
     * 无锁无拷贝，彻底避免并发 put 死锁/残缺 map 与主线程读盘卡顿。
     */
    private static final Object WRITE_LOCK = new Object();
    private static volatile android.content.Context explicitContext;

    /**
     * 不可变快照：读路径（Cfg.bool 等高频 hook）直接读这个 volatile 引用，
     * 零锁、零拷贝、零磁盘 IO——彻底避免 hook 在主线程时读盘卡顿。
     * 只有后台定时刷新或写入成功时才整体替换引用。
     */
    private static volatile Map<String, String> SNAPSHOT =
            java.util.Collections.emptyMap();
    private static volatile long snapshotAt = -1L;
    private static final long REFRESH_INTERVAL_MS = 1000L;
    private static volatile boolean sRefresherStarted = false;

    private ConfigStore() {
    }

    /** 启动后台定时刷新（只调用一次）。读盘全部在这个后台线程做。 */
    private static void ensureRefresher() {
        if (sRefresherStarted) return;
        synchronized (WRITE_LOCK) {
            if (sRefresherStarted) return;
            sRefresherStarted = true;
        }
        Thread t = new Thread(new Runnable() {
            @Override public void run() {
                while (true) {
                    try {
                        Thread.sleep(REFRESH_INTERVAL_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!isHostContext()) continue;
                    Map<String, String> fresh = readStore();
                    if (fresh != null && !fresh.isEmpty()) {
                        publishSnapshot(fresh);
                    }
                }
            }
        }, "dmpurify-cfg-refresh");
        t.setDaemon(true);
        t.start();
    }

    /** 整体替换不可变快照。 */
    private static void publishSnapshot(Map<String, String> map) {
        SNAPSHOT = java.util.Collections.unmodifiableMap(
                new HashMap<String, String>(map));
        snapshotAt = System.currentTimeMillis();
    }

    // ------------------------------------------------------------ 读

    /** 读单个键；不存在返回 null。 */
    public static String read(String key) {
        if (key == null) {
            return null;
        }
        Map<String, String> all = loadAll();
        return all == null ? null : all.get(key);
    }

    /**
     * 读全部键值。高频读路径：直接返回 volatile 不可变快照，零锁零拷贝零 IO。
     * 首次调用会同步加载一次（之后由后台线程刷新）；读失败返回 null。
     */
    public static Map<String, String> loadAll() {
        android.content.Context context = appCtx();
        if (context == null || !HOST_PACKAGE.equals(context.getPackageName())) {
            XLog.w(TAG, "配置只在宿主进程读取；模块管理器不维护第二份配置");
            return null;
        }
        ensureRefresher();
        Map<String, String> snap = SNAPSHOT;
        if (snapshotAt > 0 && !snap.isEmpty()) {
            return snap;
        }
        // 首次：同步加载一次，建立初始快照
        Map<String, String> out = readOrMigrate();
        if (out != null && !out.isEmpty()) {
            publishSnapshot(out);
            return SNAPSHOT;
        }
        XLog.w(TAG, "读取失败（返回 null，调用方不得用默认值覆盖文件）");
        return null;
    }

    public static void setContext(android.content.Context context) {
        if (context == null) return;
        // 宿主启动早期 getApplicationContext() 可能返回 null，
        // 此时直接保存传入的 Context，否则后续 storeFile() 会一直拿不到路径。
        android.content.Context app;
        try {
            app = context.getApplicationContext();
        } catch (Throwable t) {
            app = null;
        }
        explicitContext = app != null ? app : context;
        XLog.i(TAG, "config context set: " + explicitContext.getPackageName()
                + " filesDir=" + explicitContext.getFilesDir());
    }

    public static boolean isHostContext() {
        android.content.Context context = appCtx();
        return context != null && HOST_PACKAGE.equals(context.getPackageName());
    }

    public static boolean hasLocalConfig() {
        if (!isHostContext()) return true;
        File f = storeFile();
        if (f == null) return true;
        // 私有配置真身：文件存在即视为有配置，绝不覆盖
        if (f.exists() && f.length() > 0) return true;
        // 宿主私有旧位置存在也算
        File legacyPrivate = privateConfigFile();
        if (legacyPrivate != null && legacyPrivate.exists()) return true;
        // 外置公共目录的旧 config.json 不作为"已有配置"依据。
        // 陷阱（寄生 LSP 实测）：外置文件属主是别的 uid / media_rw，
        // 宿主进程看得见 exists()=true 但读不到内容，于是这里误判为"配置存在但不可读"，
        // ensureDefault 拒绝创建默认配置 -> 所有开关读成 false -> 全部功能失效。
        // 配置真身早已在宿主私有目录，外置文件只做一次性只读迁移（由 readLegacyJson 处理）。
        return false;
    }

    /**
     * 宿主私有目录（filesDir），供日志/报告等附属文件统一落点。
     * 拿不到宿主 Context 时返回 null，调用方需自行降级（只写 logcat）。
     */
    public static java.io.File privateDir() {
        android.content.Context ctx = appCtx();
        if (ctx == null || !HOST_PACKAGE.equals(ctx.getPackageName())) return null;
        return ctx.getFilesDir();
    }

    /** 私有配置真身文件是否存在且可读（外置公共目录不参与判断）。 */
    public static boolean hasReadableStoreFile() {
        File f = storeFile();
        return f != null && f.exists() && f.length() > 0 && f.canRead();
    }

    /** 清缓存，下次读取拿最新文件。 */
    public static void invalidate() {
        // 立即从文件重建快照，保证开关切换后 UI 与 hook 马上读到新值，
        // 不必等后台 1s 刷新。读盘在调用线程只发生在写入时（低频）。
        Map<String, String> fresh = readStore();
        if (fresh != null && !fresh.isEmpty()) {
            publishSnapshot(fresh);
        }
    }

    /** 配置真身：宿主私有目录下的 JSON 文件（不需要任何存储权限）。 */
    private static File storeFile() {
        android.content.Context context = appCtx();
        if (context == null || !HOST_PACKAGE.equals(context.getPackageName())) return null;
        return new File(context.getFilesDir(), "dmpurify_config.json");
    }

    /** 读配置真身；文件不存在/解析失败/为空都返回 null（调用方据此决定是否建默认值）。 */
    private static Map<String, String> readStore() {
        File f = storeFile();
        if (f == null || !f.exists()) return null;
        String text = tryReadFile(f.getAbsolutePath());
        if (text == null) return null;
        Map<String, String> out = new HashMap<String, String>();
        parseJson(text, out);
        return out.isEmpty() ? null : out;
    }

    /** 写配置真身：原子写 + 回读校验。 */
    private static boolean writeStore(Map<String, String> kv) {
        File f = storeFile();
        if (f == null) return false;
        String json = toJson(kv);
        if (!writeAtomic(f.getAbsolutePath(), json)) {
            XLog.e(TAG, "写入失败：" + f.getName());
            return false;
        }
        String back = tryReadFile(f.getAbsolutePath());
        if (back == null) return false;
        Map<String, String> check = new HashMap<String, String>();
        parseJson(back, check);
        if (!sameMap(check, kv)) {
            XLog.e(TAG, "写入后回读不一致，按失败处理");
            return false;
        }
        XLog.i(TAG, "配置写入并校验成功（" + kv.size() + " 项）");
        return true;
    }

    /**
     * 读取入口：只用私有 JSON，不再走 MMKV。
     *
     * MMKV 的 MULTI_PROCESS_MODE 在本机会在只读时卡住主线程（实测永久阻塞），
     * 而且它需要加载 native 库。宿主私有 JSON 同样不需要存储权限，且没有这些问题。
     * 旧配置（MMKV / 共享 JSON）只在文件缺失时做一次性迁移。
     */
    private static Map<String, String> readOrMigrate() {
        Map<String, String> store = readStore();
        if (store != null) return store;

        // 首次运行：尝试从旧位置迁入一次（写入需持 WRITE_LOCK，避免与 updateBoolean 竞争）
        Map<String, String> legacy = readLegacyJson();
        if (legacy != null && !legacy.isEmpty()) {
            synchronized (WRITE_LOCK) {
                writeStore(legacy);
            }
            XLog.i(TAG, "旧配置已迁入私有 JSON（" + legacy.size() + " 项）");
            return legacy;
        }
        return null;
    }

    /** 一次性只读旧 JSON 配置（宿主私有文件 / 共享文件 / MediaStore / 早期路径）。 */
    private static Map<String, String> readLegacyJson() {
        // 只读宿主私有目录下的旧配置文件；公共存储与 MediaStore 一律不参与，
        // 寄生 LSP 下那些文件uid不符、读不到，还会误触发"配置存在但不可读"。
        File file = privateConfigFile();
        if (file != null && file.exists()) {
            return parseConfigFile(file);
        }
        return null;
    }

    private static Map<String, String> readAllOrNull() {
        return readStore();
    }

    private static Map<String, String> parseConfigFile(File file) {
        return parseConfigText(tryReadFile(file.getAbsolutePath()));
    }

    private static Map<String, String> parseConfigText(String text) {
        if (text == null) return null;
        Map<String, String> values = new HashMap<String, String>();
        parseJson(text, values);
        return values.isEmpty() ? null : values;
    }

    private static File privateConfigFile() {
        String path = privateConfigPath();
        return path == null ? null : new File(path);
    }

    private static String privateConfigPath() {
        android.content.Context context = appCtx();
        if (context == null || !HOST_PACKAGE.equals(context.getPackageName())) return null;
        return new File(context.getFilesDir(), "anime-republic-config.json").getAbsolutePath();
    }

    public static String activeConfigPath() {
        File f = storeFile();
        return f == null ? "(no host context)" : f.getAbsolutePath();
    }

    private static String tryReadFile(String p) {
        try {
            File f = new File(p);
            if (!f.exists() || !f.canRead()) {
                return null;
            }
            Reader r = new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8);
            try {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int n;
                while ((n = r.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
                return sb.toString();
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            XLog.w(TAG, "读 " + p + " 失败: " + t.getClass().getSimpleName());
            return null;
        }
    }

    // ------------------------------------------------------------ 写

    /**
     * 写全部键值（原子 + 回读校验）。
     *
     * @return true 只有「真的写进去且内容一致」才返回 true
     */
    public static boolean writeAll(Map<String, String> kv) {
        if (kv == null || kv.isEmpty()) {
            XLog.e(TAG, "写入中止：空数据");
            return false;
        }
        if (!isHostContext()) {
            XLog.w(TAG, "拒绝写入：非宿主上下文");
            return false;
        }
        synchronized (WRITE_LOCK) {
            boolean ok = writeStore(kv);
            invalidate();
            return ok;
        }
    }

    public static boolean updateBoolean(String key, boolean value) {
        if (!ConfigKeys.isSwitch(key) || !isHostContext()) return false;
        synchronized (WRITE_LOCK) {
            return updateBooleanLocal(key, value);
        }
    }

    static boolean updateBooleanLocal(String key, boolean value) {
        if (!ConfigKeys.isSwitch(key)) return false;
        synchronized (WRITE_LOCK) {
            Map<String, String> current = readAllOrNull();
            if (current == null) {
                if (hasLocalConfig()) return false;
                current = defaults();
            } else {
                addMissingDefaults(current);
            }
            current.put(key, value ? "true" : "false");
            return writeAll(current);
        }
    }

    public static boolean repairMissingKeysWithBackup() {
        if (!isHostContext()) return false;
        synchronized (WRITE_LOCK) {
            Map<String, String> current = readAllOrNull();
            boolean exists = hasLocalConfig();
            if (exists && !backupConfig()) {
                XLog.e(TAG, "配置备份失败，取消修复");
                return false;
            }
            if (current == null) {
                if (exists) {
                    XLog.e(TAG, "配置存在但无法解析/读取；已保留原文件，未覆盖");
                    return false;
                }
                current = defaults();
            } else {
                addMissingDefaults(current);
            }
            return writeAll(current);
        }
    }

    private static Map<String, String> defaults() {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (String key : ConfigKeys.ALL) out.put(key, ConfigKeys.defaultOf(key));
        out.put("watchFactor", "30");
        return out;
    }

    private static void addMissingDefaults(Map<String, String> values) {
        for (String key : ConfigKeys.ALL) {
            if (!values.containsKey(key)) values.put(key, ConfigKeys.defaultOf(key));
        }
    }

    public static boolean backupCurrentConfig() {
        if (!isHostContext()) return false;
        synchronized (WRITE_LOCK) {
            return backupConfig();
        }
    }

    private static boolean backupConfig() {
        try {
            // 只读宿主私有目录，公共存储/MediaStore 一律不参与（寄生 LSP 下 uid 不符读不到）。
            File hostDir = privateDir();
            if (hostDir == null) return false;
            File source = new File(hostDir, "dmpurify_config.json");
            if (!source.exists()) {
                source = privateConfigFile();
            }
            if (source == null || !source.exists()) return false;
            byte[] data;
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            try (java.io.InputStream in = new FileInputStream(source)) {
                byte[] chunk = new byte[8192];
                int n;
                while ((n = in.read(chunk)) >= 0) buffer.write(chunk, 0, n);
            }
            data = buffer.toByteArray();
            File dir = hostDir;
            if (dir == null || (!dir.exists() && !dir.mkdirs())) return false;
            File backup = new File(dir, "config.json.bak." + System.currentTimeMillis());
            File temporary = new File(dir, backup.getName() + ".tmp");
            try (java.io.FileOutputStream out = new java.io.FileOutputStream(temporary, false)) {
                out.write(data);
                out.flush();
                out.getFD().sync();
            }
            if (!temporary.renameTo(backup)) {
                temporary.delete();
                return false;
            }
            XLog.i(TAG, "配置备份已保存: " + backup.getName());
            return true;
        } catch (Throwable t) {
            XLog.e(TAG, "配置备份失败: " + t.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean writeAtomic(String path, String text) {
        File tmp = null;
        try {
            File f = new File(path);
            File dir = f.getParentFile();
            if (dir == null || (!dir.exists() && !dir.mkdirs())) {
                return false;
            }
            tmp = new File(dir, "config.json.tmp." + android.os.Process.myPid()
                    + "." + Thread.currentThread().getId() + "." + System.nanoTime());
            java.io.FileOutputStream os = new java.io.FileOutputStream(tmp, false);
            try {
                os.write(text.getBytes(StandardCharsets.UTF_8));
                os.flush();
                os.getFD().sync();
            } finally {
                os.close();
            }
            // rename(2) 会原子替换已存在的目标：要么旧文件在、要么新文件在，
            // 不存在中间态。绝不能先 delete 再 rename——删除后 rename 失败就丢配置，
            // 触发"所有功能同时失效"。rename 失败时保留旧文件，直接返回 false。
            if (tmp.renameTo(f)) {
                return true;
            }
            XLog.w(TAG, "原子写 rename 失败（旧文件已保留）" + f.getName());
            return false;
        } catch (Throwable t) {
            XLog.w(TAG, "写 " + path + " 失败: " + t.getClass().getSimpleName());
            return false;
        } finally {
            // 无论成败都清理临时文件，避免残留。
            if (tmp != null && tmp.exists()) {
                tmp.delete();
            }
        }
    }

    private static boolean sameMap(Map<String, String> a, Map<String, String> b) {
        if (a.size() != b.size()) {
            return false;
        }
        for (Map.Entry<String, String> e : b.entrySet()) {
            String av = a.get(e.getKey());
            if (av == null || !av.equals(e.getValue())) {
                // 布尔值宽松比较：true/1 等价
                if ("true".equalsIgnoreCase(av) && "true".equalsIgnoreCase(e.getValue())) {
                    continue;
                }
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------ JSON
    // 用 Android 自带的 org.json，正确转义换行、Unicode 转义、引号、反斜杠，
    // 不再手写解析器（手写版处理不了转义，key 也没转义）。

    /** 扁平 JSON 序列化（布尔/整数裸写，其余按字符串）。 */
    public static String toJson(Map<String, String> kv) {
        org.json.JSONObject o = new org.json.JSONObject();
        for (Map.Entry<String, String> e : kv.entrySet()) {
            String v = e.getValue();
            try {
                if (v == null) {
                    o.put(e.getKey(), false);
                    continue;
                }
                String t = v.trim();
                if ("true".equalsIgnoreCase(t) || "false".equalsIgnoreCase(t)) {
                    o.put(e.getKey(), Boolean.parseBoolean(t));
                } else if (t.matches("-?\\d+")) {
                    try {
                        o.put(e.getKey(), Long.parseLong(t));
                    } catch (NumberFormatException ex) {
                        o.put(e.getKey(), v);
                    }
                } else {
                    o.put(e.getKey(), v);
                }
            } catch (org.json.JSONException je) {
                XLog.w(TAG, "JSON put 失败: " + e.getKey());
            }
        }
        return o.toString();
    }

    /** 扁平 JSON 解析：任何值统一转成字符串，调用方按 bool/long 语义自行解释。 */
    public static void parseJson(String body, Map<String, String> out) {
        if (body == null) {
            return;
        }
        try {
            org.json.JSONObject o = new org.json.JSONObject(body);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = o.opt(k);
                out.put(k, v == null ? null : String.valueOf(v));
            }
        } catch (Throwable t) {
            XLog.w(TAG, "JSON 解析失败: " + t.getClass().getSimpleName());
        }
    }

    /** 宿主 Context：优先显式设置的，否则反射当前 Application。 */
    private static android.content.Context appCtx() {
        android.content.Context explicit = explicitContext;
        if (explicit != null) return explicit;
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
