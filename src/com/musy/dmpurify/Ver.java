package com.musy.dmpurify;

/**
 * 模块版本号的唯一来源。
 *
 * 之前版本号散落在 Manifest、build.sh、Init 日志、HookReportVer 四五个地方，
 * 实际已经出现 `writeHooks("2.7.1")` 与 versionName 2.8 对不上的情况，
 * 排查时无法确认装的到底是哪一版。统一从这里取。
 */
public final class Ver {

    private Ver() {
    }

    /** 与 AndroidManifest 的 versionName 保持一致 */
    public static final String NAME = "2.9.9";

    /** 与 AndroidManifest 的 versionCode 保持一致 */
    public static final int CODE = 23;
}
