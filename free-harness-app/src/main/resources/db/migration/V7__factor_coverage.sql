-- V7 · 拆分因子覆盖账本：factor_coverage（独立于 K 线周期）
--
-- 旧 data_coverage 同时承载 K 线覆盖与因子覆盖列；本迁移建 factor_coverage 表，
-- 数据迁移（旧列 → factor_coverage、data_coverage 重建）由 KLineStore 构造时幂等
-- 完成，避免与 Store 建表顺序耦合。

CREATE TABLE IF NOT EXISTS factor_coverage (
    market         CHAR(2)   NOT NULL,
    code           CHAR(6)   NOT NULL,
    first_date     DATE,
    last_date      DATE,
    factor_version BIGINT    DEFAULT 0,
    updated_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (market, code)
);
