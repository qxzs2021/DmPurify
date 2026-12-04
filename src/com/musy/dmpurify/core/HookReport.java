package com.musy.dmpurify.core;

import java.io.File;

import org.json.JSONObject;

import android.content.Context;

import com.musy.dmpurify.FileCfg;

/**
 * 跨进程状态报告：目标应用进程写，设置界面读。
 *
 * 文件：宿主私有目录 filesDir/hook_report.json（不需要存储权限）
 *
 * 内容：
 * {
 *   "time"  : 毫秒时间戳（写入时刻，用于判断新鲜度）
 *   "ver"   : 模块版本
 *   "hooks" : { "guard":"1", "reward":"1", ... }   ← HookStatus 的快照
 *   "login" : "true" / "false"                     ← 登录状态（未知时缺省）
 *   "run"   : 最近一次自动化动作描述
 * }
 *
 * 写入方：目标应用进程（Init 装完 hook 后、Boot 登录态变化时、WelfareAuto 派发时）。
 * 读取方：设置界面（状态仪表盘、自检）。
 *
 * 安全：只写布尔/枚举/版本号，不写 Token、Cookie 等认证信息。
 */
public final class HookReport {

    // 报告文件统一落到宿主私有目录，不再走公共存储。拿不到 Context 返回 null。
    static File reportFile() {
        java.io.File d = ConfigStore.privateDir();
        return d == null ? null : new File(d, "hook_report.json");
    }

    /** 报告被判定为"新鲜"的最大年龄（毫秒）：超过视为目标未运行 */
    public static final long FRESH_MS = 2L * 60L * 1000L;

    /** 报告被判定为"模块近期加载过"的最大年龄 */
    public static final long LOADED_MS = 24L * 60L * 60L * 1000L;

    /** 同一进程内节流：登录状态没变就不重复写盘 */
    private static volatile String sLastLogin = null;
    private static volatile long sLastWrite = 0L;
    private static volatile String sLastRun = "";

    private HookReport() {
    }

    // ------------------------------------------------------------ 写（App 进程）

    /** Hook 安装完成时调用（登录状态未知，缺省不写）。 */
    private static volatile java.util.Map<String, Boolean> sHooks = null;

    private static volatile java.util.Set<String> sEntered =
            new java.util.LinkedHashSet<>();

    /** 目标进程每次写报告前同步最新触发集合（Boot 调用）。 */
    public static void setEntered(java.util.Set<String> entered) {
        if (entered != null) {
            sEntered = new java.util.LinkedHashSet<>(entered);
        }
    }

    public static void writeHooks(String ver, java.util.Map<String, Boolean> hooks) {
        if (hooks != null) {
            sHooks = new java.util.LinkedHashMap<>(hooks);
        }
        writeInternal(ver, hooks, null, "hooks ready", 0L);
    }

    /** 心跳：目标进程存活时定期刷新时间戳（内容不变）。 */
    public static void heartbeat(java.util.Map<String, Boolean> hooks, Boolean login) {
        if (hooks != null) {
            sHooks = new java.util.LinkedHashMap<>(hooks);
        }
        if (login != null) {
            sLastLogin = login ? "true" : "false";
        }
        writeInternal(HookReportVer.V, sHooks, sLastLogin,
                sLastRun == null || sLastRun.length() == 0 ? "running" : sLastRun, 0L);
    }

    /** 登录状态变化时调用（Boot 探针）。 */
    public static void writeLogin(String ver, java.util.Map<String, Boolean> hooks,
                                  boolean login) {
        String l = login ? "true" : "false";
        if (l.equals(sLastLogin)) {
            return; // 没变化不写盘
        }
        sLastLogin = l;
        if (hooks != null) {
            sHooks = new java.util.LinkedHashMap<>(hooks);
        }
        writeInternal(ver, sHooks, l, sLastRun, 0L);
    }

    /** 自动化派发/完成时调用（WelfareAuto）。 */
    public static void noteRun(String what) {
        if (what == null || what.equals(sLastRun)) {
            return;
        }
        sLastRun = what;
        writeInternal(HookReportVer.V, sHooks, sLastLogin, what, 0L);
    }

    /** 版本号常量（避免循环依赖 Init）。统一取 Ver.NAME，杜绝 2.8 里写死 2.7.1 的问题。 */
    public static final class HookReportVer {
        public static final String V = com.musy.dmpurify.Ver.NAME;
    }

    /** 失败原因映射（hook 名 -> 原因），由 HookStatus.noteFail 填充 */
    private static volatile java.util.Map<String, String> sFailed = null;

    /**
     * 全量状态写入：注册结果 + 失败原因 + 已触发集合。
     *
     * 这是 2.9 新增的统一入口——以前只有 writeHooks（注册快照），
     * 失败原因和触发集合要么没写、要么分几次写，界面拿到的永远是半份数据。
     */
    public static void writeState(String ver,
                                  java.util.Map<String, Boolean> hooks,
                                  java.util.Map<String, String> failed,
                                  java.util.Set<String> entered) {
        if (hooks != null) {
            sHooks = new java.util.LinkedHashMap<>(hooks);
        }
        if (failed != null) {
            sFailed = new java.util.LinkedHashMap<>(failed);
        }
        if (entered != null) {
            sEntered = new java.util.LinkedHashSet<>(entered);
        }
        writeInternal(ver, sHooks, sLastLogin, sLastRun, 0L);
    }

    private static void writeInternal(String ver, java.util.Map<String, Boolean> hooks,
                                      String login, String run, long extra) {
        synchronized (HookReport.class) {
            try {
                long now = System.currentTimeMillis();
                if (now - sLastWrite < 300L) {
                    return; // 节流：300ms 内不重复写盘
                }
                sLastWrite = now;
                JSONObject o = new JSONObject();
                o.put("time", now);
                o.put("ver", ver == null ? "" : ver);
                JSONObject h = new JSONObject();
                if (hooks != null) {
                    for (java.util.Map.Entry<String, Boolean> e : hooks.entrySet()) {
                        h.put(e.getKey(), e.getValue() ? "1" : "0");
                    }
                }
                o.put("hooks", h);
                JSONObject f = new JSONObject();
                if (sFailed != null) {
                    for (java.util.Map.Entry<String, String> e : sFailed.entrySet()) {
                        f.put(e.getKey(), e.getValue() == null ? "unknown" : e.getValue());
                    }
                }
                o.put("failed", f);
                org.json.JSONArray en = new org.json.JSONArray();
                if (sEntered != null) {
                    for (String n : sEntered) {
                        en.put(n);
                    }
                }
                o.put("entered", en);
                if (login != null) {
                    o.put("login", login);
                }
                o.put("run", run == null ? "" : run);
                File target = reportFile();
                if (target == null) return;
                File d = target.getParentFile();
                if (d != null && !d.exists()) {
                    d.mkdirs();
                }
                File tmp = new File(d, "hook_report.json.tmp");
                java.io.FileOutputStream os = new java.io.FileOutputStream(tmp, false);
                try {
                    os.write(o.toString().getBytes("UTF-8"));
                    os.flush();
                } finally {
                    os.close();
                }
                if (!tmp.renameTo(target)) {
                    // rename 失败 → 直接覆盖写
                    java.io.FileOutputStream os2 =
                            new java.io.FileOutputStream(target, false);
                    try {
                        os2.write(o.toString().getBytes("UTF-8"));
                    } finally {
                        os2.close();
                    }
                    tmp.delete();
                }
            } catch (Throwable t) {
                // 写报告失败不影响主功能
            }
        }
    }

    // ------------------------------------------------------------ 读（设置界面）

    public static final class Snapshot {
        public boolean exists;
        public long time;
        public String ver = "";
        public java.util.Map<String, Boolean> hooks = new java.util.LinkedHashMap<>();
        /** hook 名 -> 失败原因（2.9 新增，界面用来显示"断在哪一环"） */
        public java.util.Map<String, String> failed = new java.util.LinkedHashMap<>();
        public java.util.Set<String> entered = new java.util.LinkedHashSet<>();
        public Boolean login;                 // true/false/null
        public String run = "";
        public boolean parseOk;

        /** 距上次报告的毫秒数（负数=时钟偏差，按 0 处理） */
        public long age(long now) {
            long a = now - time;
            return a < 0 ? 0 : a;
        }
    }

    /** 读取报告；不存在或解析失败返回 exists=false 的空快照。 */
    public static Snapshot read() {
        Snapshot s = new Snapshot();
        try {
            File f = reportFile();
            if (f == null || !f.exists()) {
                return s;
            }
            s.exists = true;
            byte[] buf = new byte[(int) Math.min(f.length(), 65536L)];
            java.io.FileInputStream is = new java.io.FileInputStream(f);
            int n = is.read(buf);
            is.close();
            if (n <= 0) {
                return s;
            }
            JSONObject o = new JSONObject(new String(buf, 0, n, "UTF-8"));
            s.parseOk = true;
            s.time = o.optLong("time", 0L);
            s.ver = o.optString("ver", "");
            JSONObject h = o.optJSONObject("hooks");
            if (h != null) {
                java.util.Iterator<String> it = h.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    s.hooks.put(k, "1".equals(h.optString(k)));
                }
            }
            if (o.has("login")) {
                s.login = o.optBoolean("login");
            }
            JSONObject fl = o.optJSONObject("failed");
            if (fl != null) {
                java.util.Iterator<String> fit = fl.keys();
                while (fit.hasNext()) {
                    String k = fit.next();
                    s.failed.put(k, fl.optString(k, "unknown"));
                }
            }
            org.json.JSONArray en = o.optJSONArray("entered");
            if (en != null) {
                for (int i = 0; i < en.length(); i++) {
                    s.entered.add(en.optString(i));
                }
            }
            s.run = o.optString("run", "");
        } catch (Throwable t) {
            s.parseOk = false;
        }
        return s;
    }
}
