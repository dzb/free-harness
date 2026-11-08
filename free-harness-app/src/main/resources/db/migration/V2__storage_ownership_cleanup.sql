-- V2 · 0.1.5 基石版 · 存储所有权收尾（2026-11-08）
--
-- 背景：0.1.5 定稿了「多库 + 两层所有权」——同一个 SQLite 文件只承载同一类数据：
--
--   <install>/data/market.db      公共行情域：kline_* / factor_daily / fin_data /
--                                 corporate_events / universe / data_coverage /
--                                 memories(+fts) / documents(+fts)
--   <install>/data/experiments.db agent 实验域：backtest_runs / invalidation_tickets
--   <user>/accounts/{id}.db       每账号全态：account_info / account_state /
--                                 account_watchlist / portfolio_holdings / portfolio_trades
--   <user>/diagnosis/search.db    诊断 FTS 派生索引：diagnosis_fts(+_meta)
--
-- 本迁移处理 market.db 里的**跨域遗留**：invalidation_tickets 已迁 experiments.db
-- （RegistryAbsorbMigration 负责行搬运），旧表壳留在主库，DROP 掉避免双写歧义。
--
-- 为什么各 Store 仍保留自己的 ensureTable（而不是把 23 张表全迁到这里）：
--   1) 迁移框架只跑主 Database（market.db）。上表列出的另外三个库**根本不在**
--      迁移框架的覆盖范围内，把它们的 DDL 搬进来会直接造出无表的库。
--   2) Store 必须能独立构造——17 处测试与运维工具用裸 Database 直接 new Store
--      （new KlineStore(db, ...) 等），不经容器也就不跑迁移。ensureTable 是
--      「Store 自带 schema」的契约，不是待清理的样板。

DROP TABLE IF EXISTS invalidation_tickets;

-- 顺带清理 0.1.5 之前的历史残留（若存在）：
-- 旧 dev 池 shared/ 与 users/ 层已由 AgentApp.migrateLayout 收编，库内无需处理。
