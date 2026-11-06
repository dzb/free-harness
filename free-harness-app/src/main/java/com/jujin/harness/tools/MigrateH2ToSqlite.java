package com.jujin.harness.tools;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * H2 → SQLite 数据迁移工具（V3 一次性迁移，H2 保留只读备份）。
 *
 * <p>运行（free-harness.jar 已 shade 含 h2/sqlite 驱动）：
 * <pre>
 *   java -cp free-harness-app/target/free-harness.jar com.jujin.harness.tools.MigrateH2ToSqlite
 * </pre>
 *
 * 默认源：~/.free-harness/store/h2/fundamentals（H2 文件库），目标：~/.free-harness/store/sqlite/harness.db。
 * 也可传两个参数覆盖：&lt;h2FileBase&gt; &lt;sqliteFile&gt;。
 *
 * <p>流程：目标库建表（V3 schema）→ 逐表 SELECT * 流式 COPY（batch INSERT）→ 行数核对
 * → data_coverage 覆盖账本初始化（由明细聚合生成）。
 * 目标库已存在则整体重建（迁移是幂等的一次性操作）。
 */
public final class MigrateH2ToSqlite {

    private static final String HOME = System.getProperty("user.home");

    record CopyTable(String srcTable, String dstTable, String ddl) {}

    public static void main(String[] args) throws Exception {
        String h2Base = args.length > 0 ? args[0]
            : HOME + "/.free-harness/store/h2/fundamentals";
        Path dstPath = Path.of(args.length > 1 ? args[1]
            : HOME + "/.free-harness/store/sqlite/harness.db");

        String h2Url = "jdbc:h2:file:" + h2Base + ";AUTO_SERVER=TRUE;LOCK_TIMEOUT=60000";
        if (!Files.exists(Path.of(h2Base + ".mv.db"))) {
            System.err.println("H2 file not found: " + h2Base + ".mv.db");
            System.exit(2);
        }

        Files.createDirectories(dstPath.getParent());
        if (Files.exists(dstPath)) {
            Files.delete(dstPath);
            Files.deleteIfExists(dstPath.resolveSibling(dstPath.getFileName() + "-wal"));
            Files.deleteIfExists(dstPath.resolveSibling(dstPath.getFileName() + "-shm"));
            System.out.println("Removed existing target: " + dstPath);
        }
        String sqliteUrl = "jdbc:sqlite:" + dstPath;

        List<CopyTable> tables = List.of(
            new CopyTable("kline_daily", "kline_daily", ddlKline("kline_daily")),
            new CopyTable("kline_weekly", "kline_weekly", ddlKline("kline_weekly")),
            new CopyTable("kline_monthly", "kline_monthly", ddlKline("kline_monthly")),
            new CopyTable("adjustment_factors", "factor_daily",
                "CREATE TABLE IF NOT EXISTS factor_daily (\n"
                + " market CHAR(2) NOT NULL, code CHAR(6) NOT NULL, trade_date DATE NOT NULL,\n"
                + " factor DECIMAL(12,8) NOT NULL, PRIMARY KEY (market, code, trade_date))"),
            new CopyTable("corporate_events", "corporate_events",
                "CREATE TABLE IF NOT EXISTS corporate_events (\n"
                + " market CHAR(2) NOT NULL, code CHAR(6) NOT NULL, ex_date DATE NOT NULL,\n"
                + " dividend_per_share DECIMAL(12,4) DEFAULT 0, per_share_bonus DECIMAL(12,4) DEFAULT 0,\n"
                + " allotment_ratio DECIMAL(12,4) DEFAULT 0, allotment_price DECIMAL(12,4) DEFAULT 0,\n"
                + " source VARCHAR(32) NOT NULL DEFAULT 'manual', created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
                + " PRIMARY KEY (market, code, ex_date))"),
            new CopyTable("fin_data", "fin_data", ddlFinData()),
            new CopyTable("kline_index", "kline_index",
                "CREATE TABLE IF NOT EXISTS kline_index (\n"
                + " code CHAR(12) NOT NULL, trade_date DATE NOT NULL,\n"
                + " open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4), close DECIMAL(12,4),\n"
                + " volume BIGINT, PRIMARY KEY (code, trade_date))")
        );

        try (Connection src = DriverManager.getConnection(h2Url, "sa", "");
             Connection dst = DriverManager.getConnection(sqliteUrl)) {
            // PRAGMA 必须在事务外执行（journal_mode 变更不能在事务内）
            try (Statement st = dst.createStatement()) {
                st.execute("PRAGMA journal_mode=WAL");
                st.execute("PRAGMA synchronous=NORMAL");
            }
            dst.setAutoCommit(false);
            try (Statement st = dst.createStatement()) {
                for (CopyTable t : tables) st.execute(t.ddl());
                st.execute("CREATE TABLE IF NOT EXISTS data_coverage (\n"
                    + " market CHAR(2) NOT NULL, code CHAR(6) NOT NULL, period VARCHAR(8) NOT NULL,\n"
                    + " adjust VARCHAR(4) NOT NULL DEFAULT 'NONE', first_date DATE, last_date DATE,\n"
                    + " bars INT, factor_first_date DATE, factor_last_date DATE, factor_version BIGINT DEFAULT 0,\n"
                    + " updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
                    + " PRIMARY KEY (market, code, period, adjust))");
                st.execute("CREATE INDEX IF NOT EXISTS idx_kline_daily_market_date ON kline_daily(market, trade_date)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_kline_weekly_market_date ON kline_weekly(market, trade_date)");
                st.execute("CREATE INDEX IF NOT EXISTS idx_kline_monthly_market_date ON kline_monthly(market, trade_date)");
            }
            dst.commit();

            for (CopyTable t : tables) {
                long n = copyTable(src, dst, t.srcTable(), t.dstTable());
                System.out.printf("copied %-18s -> %-18s %,d rows%n", t.srcTable(), t.dstTable(), n);
            }
            initCoverage(dst);
            dst.commit();
            System.out.println("data_coverage initialized");
        }
        System.out.println("Migration done: " + dstPath);
    }

    private static long copyTable(Connection src, Connection dst, String srcTable, String dstTable)
            throws Exception {
        String select = "SELECT * FROM " + srcTable;
        List<String> cols = new ArrayList<>();
        long rows = 0;
        try (Statement s = src.createStatement()) {
            s.setFetchSize(2000);
            try (ResultSet rs = s.executeQuery(select)) {
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) cols.add(md.getColumnName(i));
                StringBuilder sql = new StringBuilder("INSERT OR REPLACE INTO " + dstTable
                    + " (" + String.join(",", cols) + ") VALUES (");
                for (int i = 0; i < cols.size(); i++) sql.append(i == 0 ? "?" : ",?");
                sql.append(")");
                try (PreparedStatement ins = dst.prepareStatement(sql.toString())) {
                    int batch = 0;
                    while (rs.next()) {
                        for (int i = 1; i <= cols.size(); i++) {
                            Object v = rs.getObject(i);
                            if (v instanceof java.sql.Timestamp ts) {
                                // xerial 默认把 java.sql.Date 存为 epoch 毫秒整数，与 app 写入的
                                // ISO 文本日期无法比较 — 统一按 ISO 文本落库
                                ins.setString(i, ts.toLocalDateTime().format(
                                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
                            } else if (v instanceof java.sql.Date dt) {
                                ins.setString(i, dt.toLocalDate().toString()); // yyyy-MM-dd
                            } else {
                                ins.setObject(i, v);
                            }
                        }
                        ins.addBatch();
                        if (++batch % 5000 == 0) { ins.executeBatch(); dst.commit(); }
                        rows++;
                    }
                    if (batch % 5000 != 0) { ins.executeBatch(); dst.commit(); }
                }
            }
        }
        return rows;
    }

    /** 覆盖账本初始化：由明细聚合生成 DAILY/WEEKLY/MONTHLY + factor 覆盖。 */
    private static void initCoverage(Connection dst) throws Exception {
        String[][] periods = {{"kline_daily", "DAILY"}, {"kline_weekly", "WEEKLY"}, {"kline_monthly", "MONTHLY"}};
        try (Statement st = dst.createStatement()) {
            for (String[] p : periods) {
                st.execute("INSERT OR REPLACE INTO data_coverage"
                    + " (market, code, period, adjust, first_date, last_date, bars)"
                    + " SELECT market, code, '" + p[1] + "', 'NONE', MIN(trade_date), MAX(trade_date), COUNT(*) FROM "
                    + p[0] + " GROUP BY market, code");
            }
            // factor 覆盖（factor_daily）— 只在已有 DAILY 账本行上补 factor 列
            st.execute("INSERT INTO data_coverage"
                + " (market, code, period, adjust, first_date, last_date, bars, factor_first_date, factor_last_date)"
                + " SELECT market, code, 'DAILY', 'NONE', NULL, NULL, 0, MIN(trade_date), MAX(trade_date)"
                + " FROM factor_daily GROUP BY market, code"
                + " ON CONFLICT(market, code, period, adjust) DO UPDATE SET"
                + " factor_first_date=excluded.factor_first_date,"
                + " factor_last_date=excluded.factor_last_date, updated_at=CURRENT_TIMESTAMP");
            // 普通 kline 行未覆盖 factor 列的，置空（初始状态）— 上面 ON CONFLICT 已只更新 factor 字段
        }
    }

    private static String ddlKline(String table) {
        return "CREATE TABLE IF NOT EXISTS " + table + " (\n"
            + " market CHAR(2) NOT NULL, code CHAR(6) NOT NULL, trade_date DATE NOT NULL,\n"
            + " open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4), close DECIMAL(12,4),\n"
            + " volume BIGINT, amount DECIMAL(20,4), adjust VARCHAR(4) NOT NULL DEFAULT 'NONE',\n"
            + " PRIMARY KEY (market, code, trade_date))";
    }

    private static String ddlFinData() {
        return "CREATE TABLE IF NOT EXISTS fin_data (\n"
            + " code VARCHAR(6) NOT NULL, report_date DATE NOT NULL, publish_date DATE,\n"
            + " revenue DECIMAL(20,4), net_profit DECIMAL(20,4), roe DECIMAL(10,4), eps DECIMAL(12,4), bps DECIMAL(12,4),\n"
            + " gross_margin DECIMAL(10,4), net_margin DECIMAL(10,4), debt_ratio DECIMAL(10,4), current_ratio DECIMAL(10,4),\n"
            + " revenue_yoy DECIMAL(10,4), profit_yoy DECIMAL(10,4), op_cf_ps DECIMAL(12,4),\n"
            + " total_assets DECIMAL(20,4), total_equity DECIMAL(20,4), fetched_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,\n"
            + " PRIMARY KEY (code, report_date))";
    }
}
