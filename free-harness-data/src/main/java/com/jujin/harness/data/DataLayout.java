package com.jujin.harness.data;

import java.nio.file.Path;

/**
 * 数据布局单一真源 — 所有目录/文件路径经此类解析，禁止散落 user.home 拼接。
 *
 * <p><b>所有权重构（2026-11-07）</b>：数据根默认 {@code ~/.free-harness}，可经
 * {@code HARNESS_DATA_DIR} 环境变量或 {@code harness.data.dir} 系统属性重定向
 * （便携部署/容器/多实例）。数据按所有权二分：
 *
 * <pre>
 *   $DATA/
 *   ├── config.json / mcp.json          # 配置
 *   ├── shared/                         # ★ 公共数据（可再生；采集管线写；可只读共享）
 *   │   ├── market.db                   # 行情/因子/财务/事件/universe/data_coverage
 *   │   └── documents.db                # web 沉淀知识层（规划中）
 *   ├── users/
 *   │   ├── registry.db                 # accounts 注册表/验证账本/回测 runs/诊断 FTS
 *   │   ├── accounts/{id}.db            # 每账号交易态
│   │   └── chat/                       # 对话记忆落盘
 *   ├── market/                         # 新闻/资金流/板块 JSONL 滚动缓存（现状保留）
 *   ├── store/diagnosis/                # 诊断历史 JSONL（现状保留）
 *   ├── outputs/                        # 实验产物（可再生）
 *   ├── runtime/                        # port/pid/progress（易失）
 *   └── logs/
 * </pre>
 *
 * <p>判据：**可再生性**——公共数据丢了重采/重下即可（可打 data-pack 分发），
 * 用户数据不可再生（备份只备 users/）。
 */
public final class DataLayout {

    private DataLayout() {}

    /** 数据根（环境变量 → 系统属性 → 默认 ~/.free-harness）。 */
    public static Path dataRoot() {
        String env = System.getenv("HARNESS_DATA_DIR");
        String prop = System.getProperty("harness.data.dir");
        String root = prop != null && !prop.isBlank() ? prop
            : env != null && !env.isBlank() ? env
            : System.getProperty("user.home") + "/.free-harness";
        return Path.of(root);
    }

    public static Path configDir() { return dataRoot(); }

    public static Path configJson() { return configDir().resolve("config.json"); }

    public static Path mcpJson() { return configDir().resolve("mcp.json"); }

    // ── SQLite 分库 ─────────────────────────────────────────

    public static Path sqliteDir() { return dataRoot().resolve("store/sqlite"); }

    /** 公共库（行情/因子/财务/事件/universe/data_coverage）— 采集管线写，可再生。 */
    public static Path marketDb() { return sqliteDir().resolve("market.db"); }


    /** 用户库（accounts 注册表/验证账本/回测 runs/诊断 FTS）— 不可再生。 */
    public static Path userDb() { return sqliteDir().resolve("registry.db"); }

    /** 每账号交易态目录。 */
    public static Path accountsDir() { return sqliteDir().resolve("accounts"); }

    // ── 目录 ────────────────────────────────────────────────

    /** 公共缓存（新闻/资金流/板块 JSONL 滚动窗口）。 */
    public static Path cacheDir() { return dataRoot().resolve("market"); }

    /** 诊断历史/记忆 JSONL。 */
    public static Path diagnosisDir() { return dataRoot().resolve("store/diagnosis"); }

    /** 实验产物（可再生）。 */
    public static Path outputsDir() { return dataRoot().resolve("outputs"); }

    /** 运行时（port/pid/progress，易失）。 */
    public static Path runtimeDir() { return dataRoot().resolve("runtime"); }

    public static Path logsDir() { return dataRoot().resolve("logs"); }

    /** 用户域杂项（限流器状态等进程级状态文件）。 */
    public static Path stateDir() { return dataRoot().resolve("state"); }

    /** 对话记忆落盘目录。 */
    public static Path chatDir() { return dataRoot().resolve("users/chat"); }
}
