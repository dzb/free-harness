-- V6 · 股票富化快照收敛：stock_info.jsonl → stock_enrichment 表
--
-- 生产路径由 StockInfoEnricher 以 stock_enrichment 为当前快照真源（旧
-- stock_info.jsonl 仅在表空时一次性导入）；分类历史（行业 + 概念标签）仍由
-- stock_industry_history 承载，其 concept_tags 列由 IndustryHistoryStore 构造时
-- 幂等补齐（旧库 ALTER / 新库直接建表），不放在 SQL 迁移里以免与建表顺序耦合。

CREATE TABLE IF NOT EXISTS stock_enrichment (
    market       CHAR(2)    NOT NULL,
    code         CHAR(6)    NOT NULL,
    industry     TEXT,
    concept_tags TEXT,
    enriched_at  TEXT,
    updated_at   TIMESTAMP  DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (market, code)
);
