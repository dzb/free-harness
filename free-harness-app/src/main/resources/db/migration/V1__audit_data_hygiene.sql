-- 审计 2026-09 · 迁移框架基线（freeway MigrationRunner, classpath db/migration/, _migrations 记账）
-- 清理账本僵尸行：旧 refreshCoverage 语义(kline 明细删空后账本未随删)遗留的 bars=0 行。
-- 新代码(KlineStore.refreshCoverageLocked 空明细显式移除)保证不再复发。
DELETE FROM data_coverage WHERE bars IS NULL OR bars = 0;
