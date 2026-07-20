package com.jujin.agent.data.db;

/**
 * SQLite DDL statements — DbStore runs these at startup to create tables.
 *
 * <p>Field naming: lowercase_with_underscores.
 * Do NOT modify published DDL — extend via MigrationRunner.
 */
final class DbSchema {

    private DbSchema() {}

    static final String STOCK_INFO = """
        CREATE TABLE IF NOT EXISTS stock_info (
            code      TEXT NOT NULL,
            market    TEXT NOT NULL DEFAULT 'CN',
            name      TEXT NOT NULL,
            exchange  TEXT,
            board     TEXT,
            industry  TEXT,
            concepts  TEXT,
            area      TEXT,
            list_date TEXT,
            status    TEXT DEFAULT 'active',
            updated_at TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market)
        )
        """;

    static final String FUNDAMENTALS = """
        CREATE TABLE IF NOT EXISTS fundamentals (
            code           TEXT NOT NULL,
            market         TEXT NOT NULL DEFAULT 'CN',
            report_date    TEXT NOT NULL,
            revenue        REAL,
            net_profit     REAL,
            roe            REAL,
            eps            REAL,
            bps            REAL,
            gross_margin   REAL,
            net_margin     REAL,
            debt_ratio     REAL,
            current_ratio  REAL,
            revenue_yoy    REAL,
            net_profit_yoy REAL,
            op_cf_per_share REAL,
            total_assets   REAL,
            total_equity   REAL,
            updated_at     TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, report_date)
        )
        """;

    static final String FUND_FLOW = """
        CREATE TABLE IF NOT EXISTS fund_flow (
            code           TEXT NOT NULL,
            market         TEXT NOT NULL DEFAULT 'CN',
            date           TEXT NOT NULL,
            content        TEXT NOT NULL DEFAULT '',   -- "主力流入 1.2亿" 等原始文本
            main_inflow    REAL DEFAULT 0,
            main_outflow   REAL DEFAULT 0,
            net_amount     REAL DEFAULT 0,
            updated_at     TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, date)
        )
        """;

    static final String NEWS = """
        CREATE TABLE IF NOT EXISTS news (
            code      TEXT NOT NULL,
            market    TEXT NOT NULL DEFAULT 'CN',
            date      TEXT NOT NULL,
            title     TEXT,                    -- 标题(最长可达数百字符)
            body      TEXT DEFAULT '',         -- 正文(可能数KB)
            sentiment INTEGER DEFAULT 0,       -- -1 负面 / 0 中性 / 1 正面
            source    TEXT,
            updated_at TEXT DEFAULT (datetime('now')),
            PRIMARY KEY (code, market, date, title)
        )
        """;

    static final String SECTOR_MEMBERS = """
        CREATE TABLE IF NOT EXISTS sector_members (
            sector_code TEXT NOT NULL,
            sector_name TEXT NOT NULL,
            stock_code  TEXT NOT NULL,
            stock_name  TEXT,
            PRIMARY KEY (sector_code, stock_code)
        )
        """;

    static final String INDEXES = """
        CREATE INDEX IF NOT EXISTS idx_fund_code_date ON fundamentals(code, report_date);
        CREATE INDEX IF NOT EXISTS idx_fund_flow_code_date ON fund_flow(code, date);
        CREATE INDEX IF NOT EXISTS idx_news_code_date ON news(code, date);
        CREATE INDEX IF NOT EXISTS idx_sector_member_stock ON sector_members(stock_code);
        CREATE INDEX IF NOT EXISTS idx_stock_industry ON stock_info(industry);
        """;

    /** All DDL statements, executed in order by DbStore. */
    static final String[] ALL = {
        STOCK_INFO, FUNDAMENTALS, FUND_FLOW, NEWS, SECTOR_MEMBERS, INDEXES
    };
}
