package com.jujin.harness.app;

import java.io.InputStream;
import java.util.Properties;

/**
 * 构建来源标记：版本 / commit / 分支 / 构建时间 / 是否有未提交改动 / 构建 JDK。
 *
 * <p>资源由 {@code scripts/write-java-build-info.sh} 在 {@code build.sh} 里生成；
 * 本地直接 {@code jeno build} 没有该资源时回退到 {@code dev}，不会让启动失败。
 * 该数据只用于排障/可复现，不参与任何交易决策。
 */
public record BuildInfo(
        String version,
        String commit,
        String branch,
        String builtAt,
        boolean dirty,
        String javaVersion
) {

    private static final BuildInfo CURRENT = load();

    public static BuildInfo current() {
        return CURRENT;
    }

    private static BuildInfo load() {
        var p = new Properties();
        try (InputStream in = BuildInfo.class.getResourceAsStream("/build-info.properties")) {
            if (in != null) {
                p.load(in);
            }
        } catch (Exception ignored) {
            // 构建标记是诊断信息，读取失败不能影响应用启动。
        }
        return new BuildInfo(
                value(p, "version", "dev"),
                value(p, "commit", "unknown"),
                value(p, "branch", "unknown"),
                value(p, "builtAt", "unknown"),
                Boolean.parseBoolean(p.getProperty("dirty", "false")),
                value(p, "javaVersion", System.getProperty("java.version", "unknown"))
        );
    }

    private static String value(Properties p, String key, String fallback) {
        String v = p.getProperty(key);
        return v == null || v.isBlank() ? fallback : v;
    }
}
