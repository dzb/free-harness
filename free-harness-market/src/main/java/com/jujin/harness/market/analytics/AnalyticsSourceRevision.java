package com.jujin.harness.market.analytics;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分析层源数据修订号（stale 指纹盲区的兜底）。
 *
 * <p>源指纹里的 rows/watermark/MAX(updated_at) 聚合并不能发现所有写入：例如
 * universe_history 同一天覆盖 name/is_st（行数/最大日期不变）、同一秒内 UPDATE 且
 * updated_at 精度只有秒。这里给每个被导出的 SQLite 源表装 INSERT/UPDATE/DELETE
 * 触发器，把 {@code analytics_source_revision(dataset, revision)} 单调递增；读取侧
 * 把 revision 追加到 sourceFingerprint.extra（{@code existing|rev=<n>}）。
 *
 * <p>幂等：每次 startup/ensure 只做 CREATE ... IF NOT EXISTS。表不存在（懒创建还没发生）
 * 时跳过，之后任意一次 ensure 会补上。revision 表不存在（旧库/单元测试）时读取方
 * 返回 null，不追加 revision，保持旧行为。
 */
public final class AnalyticsSourceRevision {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsSourceRevision.class);

    public static final String TABLE = "analytics_source_revision";
    /** 以表名作 dataset 名的 13 张源表。trading_calendar 复用 kline_daily 的 revision。 */
    private static final String[] TABLES = {
        "kline_daily", "kline_weekly", "kline_monthly", "kline_index", "factor_daily",
        "fin_data_versions", "corporate_events", "stock_master", "stock_enrichment",
        "stock_industry_history", "universe_history", "macro_series", "research_reports"
    };
    private static final Map<String, String> ALIAS = Map.of("trading_calendar", "kline_daily");
    private static final ConcurrentHashMap<String, Boolean> LOGGED = new ConcurrentHashMap<>();

    private AnalyticsSourceRevision() {}

    /** 安装 revision 表与源表触发器（幂等；可重复调用）。 */
    public static void ensure(Database db) {
        if (db == null) return;
        try {
            db.execute("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                + "dataset TEXT PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)");
        } catch (Exception e) {
            warnOnce("create:" + e.getMessage(), "analytics revision 表创建失败: {}", e.getMessage());
            return;
        }
        for (String table : TABLES) {
            try {
                if (db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name = ?", table)
                        .one(Row.class).isEmpty()) continue;
                installTrigger(db, table, "ai", "INSERT");
                installTrigger(db, table, "au", "UPDATE");
                installTrigger(db, table, "ad", "DELETE");
            } catch (Exception e) {
                warnOnce("trigger:" + table + ":" + e.getMessage(),
                    "analytics revision 触发器安装失败 ({})：{}", table, e.getMessage());
            }
        }
    }

    private static void installTrigger(Database db, String table, String suffix, String op) {
        String name = "trg_analytics_rev_" + table + "_" + suffix;
        db.execute("CREATE TRIGGER IF NOT EXISTS " + name + " AFTER " + op + " ON " + table
            + " BEGIN INSERT INTO " + TABLE + "(dataset, revision) VALUES ('" + table + "', 1)"
            + " ON CONFLICT(dataset) DO UPDATE SET revision = revision + 1; END");
    }

    /**
     * 当前 revision（字符串）；无 revision 表 → null（老库/单测未安装→不参与比较）。
     * revision 表存在但该 dataset 无行 → "0"。
     */
    public static String revision(Database db, String dataset) {
        if (db == null || dataset == null) return null;
        String key = ALIAS.getOrDefault(dataset, dataset);
        try {
            if (db.query("SELECT 1 FROM sqlite_master WHERE type='table' AND name = ?", TABLE)
                    .one(Row.class).isEmpty()) return null;
            var row = db.query("SELECT revision FROM " + TABLE + " WHERE dataset = ?", key)
                .one(Row.class);
            if (row.isEmpty()) return "0";
            String v = row.get().asString("revision");
            return v == null ? "0" : v;
        } catch (Exception e) {
            LOG.debug("analytics revision read failed ({}): {}", dataset, e.getMessage());
            return null;
        }
    }

    /** 把 revision 追加到 sourceFingerprint.extra；约定与 Python 读取/导出一致。 */
    public static String appendToExtra(String extra, String revision) {
        if (revision == null) return extra;
        return (extra == null ? "" : extra) + "|rev=" + revision;
    }

    private static void warnOnce(String key, String format, Object... args) {
        if (LOGGED.putIfAbsent(key, Boolean.TRUE) == null) {
            LOG.warn(format, args);
        }
    }
}
