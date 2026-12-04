package com.musy.dmpurify.core;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 配置体检 —— 判断配置文件当前处于什么状态。
 *
 * 状态机：
 *   OK          存在 + 可读 + 能解析 + 键齐全
 *   MISSING     文件不存在
 *   UNREADABLE  存在但读不了（权限）
 *   CORRUPT     能读但解析不出任何键（空文件/格式坏了）
 *   INCOMPLETE  能读能解析，但缺了若干键
 *   JUNK        含未知键（手改打错/旧版本残留）
 *
 * 只读取不修改。修复动作由调用方决定。
 */
public final class ConfigCheck {

    public static final int OK = 0;
    public static final int MISSING = 1;
    public static final int UNREADABLE = 2;
    public static final int CORRUPT = 3;
    public static final int INCOMPLETE = 4;
    public static final int JUNK = 5;

    public static final class Result {
        public int state = MISSING;
        public String path = ConfigStore.activeConfigPath();
        public int keyCount;
        public String detail;
        public List<String> missing = new ArrayList<String>();
        public List<String> junk = new ArrayList<String>();

        public String stateText() {
            switch (state) {
                case OK:
                    return "正常";
                case MISSING:
                    return "文件不存在";
                case UNREADABLE:
                    return "读取失败（权限）";
                case CORRUPT:
                    return "内容损坏";
                case INCOMPLETE:
                    return "不完整";
                case JUNK:
                    return "含无效键";
                default:
                    return "未知";
            }
        }
    }

    private ConfigCheck() {
    }

    /** 体检当前配置。 */
    public static Result run() {
        Result r = new Result();

        // 配置真身只在宿主私有目录，不再回退公共存储路径。
        File f = new File(ConfigStore.activeConfigPath());
        if (!f.exists()) {
            Map<String, String> m = ConfigStore.loadAll();
            if (m == null || m.isEmpty()) {
                r.state = ConfigStore.hasLocalConfig() ? UNREADABLE : MISSING;
                r.path = ConfigStore.activeConfigPath();
                r.detail = r.state == UNREADABLE
                        ? "配置可能存在但当前权限无法读取；未覆盖原文件"
                        : "所有候选路径都没有 config.json";
                return r;
            }
            r.path = ConfigStore.activeConfigPath();
            return judge(r, m);
        }
        r.path = f.getAbsolutePath();
        if (!f.canRead()) {
            r.state = UNREADABLE;
            r.path = f.getAbsolutePath();
            r.detail = "文件存在但当前进程读不了（检查所有文件访问权限）";
            return r;
        }

        Map<String, String> m = ConfigStore.loadAll();
        if (m == null) {
            r.state = UNREADABLE;
            r.detail = "目录可读，但文件内容读不出来";
            return r;
        }
        return judge(r, m);
    }

    private static Result judge(Result r, Map<String, String> m) {
        r.keyCount = m.size();
        if (m.isEmpty()) {
            r.state = CORRUPT;
            r.detail = "解析不出任何键（空文件或格式损坏）";
            return r;
        }

        // 缺键
        for (String k : ConfigKeys.ALL) {
            if (!m.containsKey(k)) {
                r.missing.add(k);
            }
        }
        // 垃圾键
        for (String k : m.keySet()) {
            if (!ConfigKeys.isKnown(k)) {
                r.junk.add(k);
            }
        }

        if (!r.junk.isEmpty()) {
            r.state = JUNK;
            r.detail = "含 " + r.junk.size() + " 个无效键: " + join(r.junk);
        } else if (!r.missing.isEmpty()) {
            r.state = INCOMPLETE;
            r.detail = "缺 " + r.missing.size() + " 个键: " + join(r.missing);
        } else {
            r.state = OK;
            r.detail = null;
        }
        return r;
    }

    private static String join(List<String> l) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < l.size() && i < 6; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(l.get(i));
        }
        if (l.size() > 6) {
            sb.append(" …");
        }
        return sb.toString();
    }

    /** 文件最后修改时间（毫秒），0 = 未知。 */
    public static long lastModified() {
        try {
            return new File(ConfigStore.activeConfigPath()).lastModified();
        } catch (Throwable t) {
            return 0L;
        }
    }
}
