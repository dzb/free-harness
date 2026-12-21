-- V5 · 股票主数据收敛：stocks.jsonl → stock_master 表
--
-- 生产路径由 StockInfoIndex 以 stock_master 为单一真源（旧 stocks.jsonl 仅在
-- 表空时由 Store 一次性导入）；无库测试/离线工具仍保留 JSONL 兼容模式。
-- 本迁移做幂等建表兜底，确保启动迁移阶段表已存在。

CREATE TABLE IF NOT EXISTS stock_master (
    market      CHAR(2)     NOT NULL,
    code        CHAR(6)     NOT NULL,
    name        TEXT        NOT NULL,
    exchange    VARCHAR(8),
    board       VARCHAR(8),
    area        TEXT,
    updated_at  TIMESTAMP   DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (market, code)
);
