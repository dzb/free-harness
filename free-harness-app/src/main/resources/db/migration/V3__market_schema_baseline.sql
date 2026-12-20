-- V3 · market.db schema 基线补齐（低风险、纯加法）
--
-- 背景：market.db 的表由各 Store 构造时 CREATE TABLE IF NOT EXISTS 懒创建，
-- 未被实例化的 Store（财务版本表 / 事件覆盖账本 / 行业历史 / 文档 RAG）会在
-- 库里缺表，导致同版本代码在不同机器上表集合漂移。
--
-- 本迁移只做幂等兜底：与各 Store 现行 DDL 保持一致，已存在的表不受影响；
-- Store 各自的 ensureTable 仍保留（独立构造/测试/运维工具契约）。
--
-- 顺带清理冗余索引 idx_universe_history_date：主键 (trade_date, code) 的前缀
-- 已覆盖按 trade_date 的查询，该索引纯冗余。

CREATE TABLE IF NOT EXISTS fin_data_versions (
    code            VARCHAR(6)    NOT NULL,
    report_date     DATE          NOT NULL,
    visible_date    DATE          NOT NULL,
    revision_id     VARCHAR(64)   NOT NULL DEFAULT 'legacy',
    observed_date   DATE,
    publish_date    DATE,
    revenue         DECIMAL(20,4),
    net_profit      DECIMAL(20,4),
    roe             DECIMAL(10,4),
    eps             DECIMAL(12,4),
    bps             DECIMAL(12,4),
    gross_margin    DECIMAL(10,4),
    net_margin      DECIMAL(10,4),
    debt_ratio      DECIMAL(10,4),
    current_ratio   DECIMAL(10,4),
    revenue_yoy     DECIMAL(10,4),
    profit_yoy      DECIMAL(10,4),
    op_cf_ps        DECIMAL(12,4),
    total_assets    DECIMAL(20,4),
    total_equity    DECIMAL(20,4),
    fetched_at      TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (code, report_date, visible_date, revision_id)
);

CREATE TABLE IF NOT EXISTS corporate_event_coverage (
    market     CHAR(2)     NOT NULL,
    code       CHAR(6)     NOT NULL,
    status     VARCHAR(16) NOT NULL,
    events     INT         NOT NULL DEFAULT 0,
    source     VARCHAR(32) NOT NULL DEFAULT 'manual',
    checked_at TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    note       TEXT,
    PRIMARY KEY (market, code)
);

CREATE TABLE IF NOT EXISTS stock_industry_history (
    market         CHAR(2)     NOT NULL,
    code           CHAR(6)     NOT NULL,
    industry       VARCHAR(64) NOT NULL,
    effective_date DATE        NOT NULL,
    source         VARCHAR(32) NOT NULL DEFAULT 'stock_info',
    created_at     TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (market, code, effective_date)
);

CREATE TABLE IF NOT EXISTS knowledge_documents (
    doc_id       TEXT PRIMARY KEY,
    source       TEXT NOT NULL,
    title        TEXT,
    url          TEXT,
    owner        TEXT NOT NULL,
    session_id   TEXT,
    content_hash TEXT NOT NULL,
    chunk_count  INTEGER NOT NULL,
    updated_at   TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS knowledge_chunks (
    chunk_id    TEXT PRIMARY KEY,
    doc_id      TEXT NOT NULL,
    chunk_index INTEGER NOT NULL,
    title       TEXT,
    content     TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_kchunks_doc ON knowledge_chunks(doc_id);

CREATE VIRTUAL TABLE IF NOT EXISTS knowledge_chunks_fts USING fts5(
    chunk_id UNINDEXED, title, content, tokenize='unicode61'
);

DROP INDEX IF EXISTS idx_universe_history_date;
