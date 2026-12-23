#!/usr/bin/env python3
"""DuckDB 分析层导出：market.db → Parquet 分区 + manifest。

设计约束：
- 单真源仍是 SQLite（market.db）；Parquet 是只读派生副本，可随时全量重建。
- 不落「共享 .duckdb 文件」：DuckDB 仅作导出/查询引擎，持久化格式是 Parquet + JSON manifest。
- 口径不固化：导出原始事实层（raw kline / factor_daily / fin_data_versions / 事件 / 维度），
  前复权 QFQ 在查询侧按 `raw(t) * f(t) / f(asOf)` 计算；不在导出时预计算 QFQ。
- 原子发布：每个数据集先写入 `.tmp-*` 目录，成功后整体替换；manifest 原子替换（临时文件 + os.replace）。
  读取方只信任 manifest 中 status=complete 的数据集。

依赖：Python `duckdb` (>=2.0)（见 scripts/requirements-analytics.txt）。

用法：
  python scripts/analytics_export.py [--db <market.db>] [--out <analytics/v1>]
      [--datasets kline_daily,factor_daily,...] [--threads 4] [--memory-limit 2GB]

默认输出目录：`<DATA_DIR>/analytics/v1`（与 Java DataLayout.analyticsDir() 对齐）。
"""

from __future__ import annotations

import argparse
import copy
import hashlib
import json
import math
import os
import re
import shutil
import sqlite3
import sys
import uuid
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from harness_layout import app_data_dir, data_root, factors_dir, home_dir, market_db, outputs_dir  # noqa: E402

GENERATOR_VERSION = "analytics-export-v1"
LAYER_VERSION = 1
PARQUET_COMPRESSION = "ZSTD"

# 数据集定义：base_sql 给出清洗后的列（日期 DATE / 数值 DOUBLE|BIGINT / 文本 VARCHAR）。
# partition_date 非空时按该 DATE 列的年份分区（路径 year=YYYY）。
DATASETS: dict[str, dict] = {
    "kline_daily": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.kline_daily",
        "base_sql": """
            SELECT market, code, CAST(trade_date AS DATE) AS trade_date,
                   CAST(open AS DOUBLE) AS open, CAST(high AS DOUBLE) AS high,
                   CAST(low AS DOUBLE) AS low, CAST(close AS DOUBLE) AS close,
                   CAST(volume AS BIGINT) AS volume, CAST(amount AS DOUBLE) AS amount
            FROM src.kline_daily
            WHERE trade_date IS NOT NULL
              AND (adjust IS NULL OR adjust = 'NONE')
        """,
    },
    "kline_index": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.kline_index",
        "base_sql": """
            SELECT code, CAST(trade_date AS DATE) AS trade_date,
                   CAST(open AS DOUBLE) AS open, CAST(high AS DOUBLE) AS high,
                   CAST(low AS DOUBLE) AS low, CAST(close AS DOUBLE) AS close,
                   CAST(volume AS BIGINT) AS volume
            FROM src.kline_index
            WHERE trade_date IS NOT NULL
        """,
    },
    "factor_daily": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.factor_daily",
        "base_sql": """
            SELECT market, code, CAST(trade_date AS DATE) AS trade_date,
                   CAST(factor AS DOUBLE) AS factor
            FROM src.factor_daily
            WHERE trade_date IS NOT NULL
        """,
    },
    "kline_weekly": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.kline_daily",
        "base_sql": """
            SELECT market, code, CAST(MAX(trade_date) AS DATE) AS trade_date, period_start,
                   arg_min(open, trade_date) AS open, MAX(high) AS high, MIN(low) AS low,
                   arg_max(close, trade_date) AS close,
                   CAST(COALESCE(SUM(volume), 0) AS BIGINT) AS volume,
                   CAST(COALESCE(SUM(amount), 0) AS DOUBLE) AS amount,
                   CAST(COUNT(*) AS BIGINT) AS bars
            FROM (
                SELECT *, COUNT(*) OVER (PARTITION BY market, code) AS code_days
                FROM (
                    SELECT market, code, CAST(trade_date AS DATE) AS trade_date,
                           CAST(date_trunc('week', CAST(trade_date AS DATE)) AS DATE) AS period_start,
                           CAST(open AS DOUBLE) AS open, CAST(high AS DOUBLE) AS high,
                           CAST(low AS DOUBLE) AS low, CAST(close AS DOUBLE) AS close,
                           CAST(volume AS BIGINT) AS volume, CAST(amount AS DOUBLE) AS amount
                    FROM src.kline_daily
                    WHERE trade_date IS NOT NULL
                      AND (adjust IS NULL OR adjust = 'NONE')
                      AND open IS NOT NULL AND high IS NOT NULL AND low IS NOT NULL
                      AND close IS NOT NULL AND volume IS NOT NULL
                ) d
            ) q
            WHERE code_days >= 20
            GROUP BY market, code, period_start
        """,
    },
    "kline_monthly": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.kline_daily",
        "base_sql": """
            SELECT market, code, CAST(MAX(trade_date) AS DATE) AS trade_date, period_start,
                   arg_min(open, trade_date) AS open, MAX(high) AS high, MIN(low) AS low,
                   arg_max(close, trade_date) AS close,
                   CAST(COALESCE(SUM(volume), 0) AS BIGINT) AS volume,
                   CAST(COALESCE(SUM(amount), 0) AS DOUBLE) AS amount,
                   CAST(COUNT(*) AS BIGINT) AS bars
            FROM (
                SELECT *, COUNT(*) OVER (PARTITION BY market, code) AS code_days
                FROM (
                    SELECT market, code, CAST(trade_date AS DATE) AS trade_date,
                           CAST(date_trunc('month', CAST(trade_date AS DATE)) AS DATE) AS period_start,
                           CAST(open AS DOUBLE) AS open, CAST(high AS DOUBLE) AS high,
                           CAST(low AS DOUBLE) AS low, CAST(close AS DOUBLE) AS close,
                           CAST(volume AS BIGINT) AS volume, CAST(amount AS DOUBLE) AS amount
                    FROM src.kline_daily
                    WHERE trade_date IS NOT NULL
                      AND (adjust IS NULL OR adjust = 'NONE')
                      AND open IS NOT NULL AND high IS NOT NULL AND low IS NOT NULL
                      AND close IS NOT NULL AND volume IS NOT NULL
                ) d
            ) q
            WHERE code_days >= 20
            GROUP BY market, code, period_start
        """,
    },
    "fin_data_versions": {
        "partition_date": "report_date",
        "watermark_sql": "SELECT MAX(CAST(visible_date AS DATE)) FROM src.fin_data_versions",
        "base_sql": """
            SELECT code, CAST(report_date AS DATE) AS report_date,
                   CAST(visible_date AS DATE) AS visible_date, revision_id,
                   CAST(observed_date AS DATE) AS observed_date,
                   CAST(publish_date AS DATE) AS publish_date,
                   CAST(revenue AS DOUBLE) AS revenue, CAST(net_profit AS DOUBLE) AS net_profit,
                   CAST(roe AS DOUBLE) AS roe, CAST(eps AS DOUBLE) AS eps,
                   CAST(bps AS DOUBLE) AS bps, CAST(gross_margin AS DOUBLE) AS gross_margin,
                   CAST(net_margin AS DOUBLE) AS net_margin, CAST(debt_ratio AS DOUBLE) AS debt_ratio,
                   CAST(current_ratio AS DOUBLE) AS current_ratio,
                   CAST(revenue_yoy AS DOUBLE) AS revenue_yoy,
                   CAST(profit_yoy AS DOUBLE) AS profit_yoy,
                   CAST(op_cf_ps AS DOUBLE) AS op_cf_ps,
                   CAST(total_assets AS DOUBLE) AS total_assets,
                   CAST(total_equity AS DOUBLE) AS total_equity,
                   fetched_at
            FROM src.fin_data_versions
            WHERE report_date IS NOT NULL
        """,
    },
    "corporate_events": {
        "partition_date": "ex_date",
        "watermark_sql": "SELECT MAX(CAST(ex_date AS DATE)) FROM src.corporate_events",
        "base_sql": """
            SELECT market, code, CAST(ex_date AS DATE) AS ex_date,
                   CAST(dividend_per_share AS DOUBLE) AS dividend_per_share,
                   CAST(per_share_bonus AS DOUBLE) AS per_share_bonus,
                   CAST(allotment_ratio AS DOUBLE) AS allotment_ratio,
                   CAST(allotment_price AS DOUBLE) AS allotment_price,
                   source, created_at
            FROM src.corporate_events
            WHERE ex_date IS NOT NULL
        """,
    },
    "stock_master": {
        "partition_date": None,
        "watermark_sql": None,
        "base_sql": """
            SELECT market, code, name, exchange, board, area, updated_at
            FROM src.stock_master
        """,
    },
    "stock_enrichment": {
        "partition_date": None,
        "watermark_sql": None,
        "base_sql": """
            SELECT market, code, industry, concept_tags, enriched_at, updated_at
            FROM src.stock_enrichment
        """,
    },
    "stock_industry_history": {
        "partition_date": "effective_date",
        "watermark_sql": "SELECT MAX(CAST(effective_date AS DATE)) FROM src.stock_industry_history",
        "base_sql": """
            SELECT market, code, industry, concept_tags,
                   CAST(effective_date AS DATE) AS effective_date, source, created_at
            FROM src.stock_industry_history
            WHERE effective_date IS NOT NULL
        """,
    },
    "universe_history": {
        "partition_date": "trade_date",
        "watermark_sql": "SELECT MAX(CAST(trade_date AS DATE)) FROM src.universe_history",
        "base_sql": """
            SELECT 'CN' AS market, code, name, CAST(is_st AS BOOLEAN) AS is_st,
                   CAST(trade_date AS DATE) AS trade_date
            FROM src.universe_history
            WHERE trade_date IS NOT NULL
        """,
    },
    "trading_calendar": {
        "partition_date": None,
        "watermark_sql": "SELECT MAX(trade_date) FROM src.kline_daily",
        "base_sql": """
            SELECT DISTINCT CAST(trade_date AS DATE) AS trade_date
            FROM src.kline_daily
            WHERE trade_date IS NOT NULL
              AND (adjust IS NULL OR adjust = 'NONE')
            ORDER BY 1
        """,
    },
    "macro_series": {
        "partition_date": None,
        "watermark_sql": "SELECT MAX(as_of) FROM src.macro_series",
        "base_sql": """
            SELECT series, period, CAST(value AS DOUBLE) AS value,
                   CAST(yoy AS DOUBLE) AS yoy, CAST(mom AS DOUBLE) AS mom,
                   unit, source, as_of
            FROM src.macro_series
        """,
    },
    "research_reports": {
        "partition_date": None,
        "watermark_sql": "SELECT MAX(fetched_at) FROM src.research_reports",
        "base_sql": """
            SELECT info_code, code, title, org, analysts, rating, rating_change,
                   CAST(publish_date AS DATE) AS publish_date, industry,
                   CAST(eps_this AS DOUBLE) AS eps_this, CAST(pe_this AS DOUBLE) AS pe_this,
                   CAST(eps_next AS DOUBLE) AS eps_next, CAST(pe_next AS DOUBLE) AS pe_next,
                   pdf_url, source, fetched_at
            FROM src.research_reports
        """,
    },
}

OUTPUT_DATASETS = ["factor_panel", "score_cache", "custom_factor_panel", "minute_bars",
                   "diagnosis_outcomes"]
DEFAULT_DATASETS = list(DATASETS.keys()) + OUTPUT_DATASETS

# 源表修订号（见 _ensure_revision_tracking）：聚合指纹看不出的 in-place 写入靠它兜底。
REVISION_TABLE = "analytics_source_revision"
REVISION_TABLES = [
    "kline_daily", "kline_weekly", "kline_monthly", "kline_index", "factor_daily",
    "fin_data_versions", "corporate_events", "stock_master", "stock_enrichment",
    "stock_industry_history", "universe_history", "macro_series", "research_reports",
]
REVISION_ALIASES = {"trading_calendar": "kline_daily"}


def _iso_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _sql_literal(text: str) -> str:
    return "'" + text.replace("'", "''") + "'"


def _quote_path(path: Path) -> str:
    return _sql_literal(path.resolve().as_posix())


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _atomic_write_json(path: Path, payload: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.tmp-{uuid.uuid4().hex[:8]}")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def _source_tables(db: Path) -> set[str]:
    con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        rows = con.execute(
            "SELECT name FROM sqlite_master WHERE type IN ('table','view')").fetchall()
        return {r[0] for r in rows}
    finally:
        con.close()


def _ensure_revision_tracking(db: Path) -> None:
    """幂等安装源表 revision 表 + INSERT/UPDATE/DELETE 触发器（与 Java 侧同 schema）。"""
    try:
        con = sqlite3.connect(str(db), timeout=30)
        try:
            con.execute(
                "CREATE TABLE IF NOT EXISTS " + REVISION_TABLE + " ("
                "dataset TEXT PRIMARY KEY, revision INTEGER NOT NULL DEFAULT 0)")
            for table in REVISION_TABLES:
                exists = con.execute(
                    "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                    (table,)).fetchone() is not None
                if not exists:
                    continue
                for suffix, op in (("ai", "INSERT"), ("au", "UPDATE"), ("ad", "DELETE")):
                    name = f"trg_analytics_rev_{table}_{suffix}"
                    con.execute(
                        f"CREATE TRIGGER IF NOT EXISTS {name} AFTER {op} ON {table} BEGIN "
                        f"INSERT INTO {REVISION_TABLE}(dataset, revision) VALUES ('{table}', 1) "
                        "ON CONFLICT(dataset) DO UPDATE SET revision = revision + 1; END")
            con.commit()
        finally:
            con.close()
    except sqlite3.Error as e:
        print(f"[analytics-export] 源表 revision 追踪未安装（继续旧指纹逻辑）: {e}",
              file=sys.stderr)


def _source_revision(con: sqlite3.Connection, dataset: str) -> str | None:
    """该 dataset 当前 revision；无 revision 表（旧库）→ None。"""
    key = REVISION_ALIASES.get(dataset, dataset)
    if con.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                   (REVISION_TABLE,)).fetchone() is None:
        return None
    row = con.execute(
        "SELECT revision FROM " + REVISION_TABLE + " WHERE dataset=?", (key,)).fetchone()
    return str(row[0]) if row is not None else "0"


def _source_signals(db: Path, tables: set[str]) -> dict:
    """源侧失效/水位信号（缺失表安全跳过）。"""
    sig: dict[str, object] = {}
    con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        if "factor_coverage" in tables:
            row = con.execute("SELECT MAX(factor_version) FROM factor_coverage").fetchone()
            if row and row[0] is not None:
                sig["factorVersionMax"] = row[0]
        if "kline_daily" in tables:
            row = con.execute("SELECT MAX(trade_date) FROM kline_daily").fetchone()
            if row and row[0] is not None:
                sig["klineLatest"] = str(row[0])[:10]
        if "universe_history" in tables:
            row = con.execute("SELECT MAX(trade_date) FROM universe_history").fetchone()
            if row and row[0] is not None:
                sig["universeSnapshot"] = str(row[0])[:10]
        if "stock_industry_history" in tables:
            row = con.execute("SELECT MAX(created_at) FROM stock_industry_history").fetchone()
            if row and row[0] is not None:
                sig["classificationLatest"] = str(row[0])[:19]
    except sqlite3.Error:
        pass
    finally:
        con.close()
    return sig


def _parquet_rows(con, path: Path) -> int:
    rows = con.execute(
        "SELECT COALESCE(SUM(num_rows), 0) FROM parquet_file_metadata(?)",
        [str(path.resolve().as_posix())]).fetchone()
    return int(rows[0] or 0)


def _format_value(v):
    if v is None:
        return None
    if isinstance(v, (list, tuple)):
        return v[0] if v else None
    return v.isoformat() if hasattr(v, "isoformat") else str(v)


def _table_exists(con: sqlite3.Connection, name: str) -> bool:
    return con.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone() is not None


def _fingerprint_row(row) -> dict | None:
    if row is None:
        return None
    return {"rows": row[0], "watermark": row[1], "extra": row[2]}


def _current_source_fingerprint(con: sqlite3.Connection, dataset: str) -> dict | None:
    """源表指纹（与 Java DuckDbAnalyticsReader / Python analytics_read 同 SQL 同格式）。"""
    if dataset in ("kline_daily", "kline_weekly", "kline_monthly", "trading_calendar"):
        if _table_exists(con, "data_coverage"):
            row = con.execute(
                "SELECT CAST(SUM(bars) AS TEXT), CAST(MAX(last_date) AS TEXT),"
                " CAST(MAX(updated_at) AS TEXT) FROM data_coverage WHERE period='DAILY'"
            ).fetchone()
            if row and row[0] not in (None, "0"):
                return _fingerprint_row(row)
        if not _table_exists(con, "kline_daily"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
            " FROM kline_daily").fetchone())
    if dataset == "kline_index":
        if not _table_exists(con, "kline_index"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
            " FROM kline_index").fetchone())
    if dataset == "factor_daily":
        if _table_exists(con, "factor_coverage"):
            row = con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(last_date) AS TEXT),"
                " CAST(COALESCE(SUM(factor_version), 0) AS TEXT) FROM factor_coverage"
            ).fetchone()
            if row and row[0] not in (None, "0"):
                return _fingerprint_row(row)
        if not _table_exists(con, "factor_daily"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
            " FROM factor_daily").fetchone())
    if dataset == "fin_data_versions":
        if not _table_exists(con, "fin_data_versions"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT),"
            " CAST(MAX(COALESCE(observed_date, visible_date, report_date)) AS TEXT),"
            " CAST(MAX(visible_date) AS TEXT) FROM fin_data_versions").fetchone())
    if dataset == "corporate_events":
        if not _table_exists(con, "corporate_events"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(ex_date) AS TEXT),"
            " CAST(MAX(created_at) AS TEXT) FROM corporate_events").fetchone())
    if dataset == "stock_master":
        if not _table_exists(con, "stock_master"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(updated_at) AS TEXT), NULL"
            " FROM stock_master").fetchone())
    if dataset == "stock_enrichment":
        if not _table_exists(con, "stock_enrichment"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(updated_at) AS TEXT),"
            " CAST(MAX(enriched_at) AS TEXT) FROM stock_enrichment").fetchone())
    if dataset == "stock_industry_history":
        if not _table_exists(con, "stock_industry_history"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(effective_date) AS TEXT),"
            " CAST(MAX(created_at) AS TEXT) FROM stock_industry_history").fetchone())
    if dataset == "universe_history":
        if not _table_exists(con, "universe_history"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
            " FROM universe_history").fetchone())
    if dataset == "macro_series":
        if not _table_exists(con, "macro_series"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(as_of) AS TEXT), NULL"
            " FROM macro_series").fetchone())
    if dataset == "research_reports":
        if not _table_exists(con, "research_reports"):
            return None
        return _fingerprint_row(con.execute(
            "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(fetched_at) AS TEXT),"
            " CAST(MAX(publish_date) AS TEXT) FROM research_reports").fetchone())
    return None


def _source_fingerprints(db: Path) -> dict[str, dict]:
    con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        out = {}
        for ds in DATASETS:
            fp = _current_source_fingerprint(con, ds)
            if fp is not None:
                if ds not in OUTPUT_DATASETS:
                    rev = _source_revision(con, ds)
                    if rev is not None:
                        fp = dict(fp)
                        fp["extra"] = ((fp.get("extra") or "") + "|rev=" + rev)
                out[ds] = fp
        return out
    finally:
        con.close()


PARTITION_INCREMENTAL_DATASETS = {
    "kline_daily", "kline_index", "factor_daily", "fin_data_versions",
    "corporate_events", "stock_industry_history", "universe_history",
}


def _read_json_file(path: Path) -> dict | None:
    try:
        if not path.is_file():
            return None
        obj = json.loads(path.read_text(encoding="utf-8"))
        return obj if isinstance(obj, dict) else None
    except Exception:
        return None


def _manifest_files_valid(out: Path, manifest: dict | None) -> bool:
    if not isinstance(manifest, dict) or manifest.get("status") != "complete":
        return False
    parts = manifest.get("partitions")
    if not isinstance(parts, list):
        return False
    base = out.resolve()
    for p in parts:
        if not isinstance(p, dict):
            return False
        rel = p.get("path")
        bytes_ = p.get("bytes")
        if not isinstance(rel, str) or not rel or not isinstance(bytes_, int):
            return False
        fp = (out / rel).resolve()
        try:
            fp.relative_to(base)
        except ValueError:
            return False
        if not fp.is_file() or fp.stat().st_size != bytes_:
            return False
    return True


def _partition_file_ok(out: Path, p: dict) -> bool:
    rel = p.get("path")
    bytes_ = p.get("bytes")
    if not isinstance(rel, str) or not isinstance(bytes_, int):
        return False
    fp = (out / rel).resolve()
    try:
        fp.relative_to(out.resolve())
    except ValueError:
        return False
    return fp.is_file() and fp.stat().st_size == bytes_


def _link_or_copy(src: Path, dst: Path) -> None:
    dst.parent.mkdir(parents=True, exist_ok=True)
    try:
        if dst.exists():
            dst.unlink()
        os.link(src, dst)
    except OSError:
        if dst.exists():
            dst.unlink()
        shutil.copy2(src, dst)


def _fp_equal(a, b) -> bool:
    return (isinstance(a, dict) and isinstance(b, dict)
            and all(a.get(k) == b.get(k) for k in ("rows", "watermark", "extra")))


def _year_fingerprints(con, base_sql: str, partition_col: str) -> dict[int, dict]:
    """每个年分区的源数据指纹：row 数 + 分区列最大值 + 全列 hash 聚合。"""
    sql = f"""
        SELECT CAST(t.year AS INTEGER) AS y,
               CAST(COUNT(*) AS VARCHAR) AS rows,
               CAST(MAX(CAST(t.{partition_col} AS DATE)) AS VARCHAR) AS watermark,
               CAST(SUM(CAST(hash(t) AS HUGEINT)) AS VARCHAR) AS extra
        FROM (SELECT *, year({partition_col}) AS year FROM ({base_sql}) q) t
        WHERE t.year IS NOT NULL
        GROUP BY t.year ORDER BY y
    """
    out: dict[int, dict] = {}
    for y, rows, wm, extra in con.execute(sql).fetchall():
        if y is None:
            continue
        out[int(y)] = {"rows": rows, "watermark": wm, "extra": extra}
    return out


def _file_inventory_fingerprint(files: list[Path], base: Path, date_re: re.Pattern) -> dict:
    """输出型数据集（factor_panel/score_cache）源文件清单指纹。"""
    entries = []
    latest = None
    for p in sorted(files):
        st = p.stat()
        try:
            rel = p.relative_to(base).as_posix()
        except ValueError:
            rel = p.as_posix()
        entries.append(f"{rel}|{st.st_size}|{st.st_mtime_ns}")
        m = date_re.search(p.name)
        if m:
            d = m.group(1)
            if latest is None or d > latest:
                latest = d
    digest = hashlib.sha256("\n".join(entries).encode("utf-8")).hexdigest()
    return {"rows": str(len(files)), "watermark": latest, "extra": digest}


def _publish_dir(tmp_dir: Path, target: Path, dataset: str) -> None:
    """Swap a freshly-built dataset directory into place; restore target on failure."""
    old = target.parent / f".old-{dataset}-{uuid.uuid4().hex[:8]}"
    moved_old = False
    try:
        if target.exists():
            os.replace(target, old)
            moved_old = True
        os.replace(tmp_dir, target)
    except Exception:
        if moved_old and not target.exists() and old.exists():
            try:
                os.replace(old, target)
            except OSError as restore_error:
                print(f"[analytics-export] rollback failed for {dataset}: {restore_error}",
                      file=sys.stderr)
        raise
    else:
        if old.exists():
            shutil.rmtree(old, ignore_errors=True)


def _recover_orphaned_publish_dirs(out: Path) -> int:
    """Recover the old dataset directory when a crash happened between the two renames."""
    try:
        children = list(out.iterdir())
    except OSError:
        return 0
    by_dataset: dict[str, list[Path]] = {}
    for p in children:
        if not p.is_dir() or not p.name.startswith(".old-"):
            continue
        rest = p.name[len(".old-"):]
        dataset, sep, _suffix = rest.rpartition("-")
        if sep and dataset:
            by_dataset.setdefault(dataset, []).append(p)
    recovered = 0
    for dataset, dirs in by_dataset.items():
        target = out / dataset
        dirs.sort(key=lambda p: p.stat().st_mtime_ns, reverse=True)
        if not target.exists():
            try:
                os.replace(dirs[0], target)
                dirs = dirs[1:]
                recovered += 1
            except OSError:
                continue
        for d in dirs:
            shutil.rmtree(d, ignore_errors=True)
    if recovered:
        print(f"[analytics-export] recovered {recovered} interrupted dataset publish(es)",
              file=sys.stderr)
    return recovered


def _export_dataset(con, db: Path, out: Path, dataset: str, spec: dict,
                    source_fingerprint: dict | None = None,
                    previous_manifest: dict | None = None,
                    incremental: bool = True) -> dict:
    base_sql = spec["base_sql"].strip()
    partition_col = spec.get("partition_date")
    use_partition_inc = (bool(partition_col) and dataset in PARTITION_INCREMENTAL_DATASETS
                         and incremental and isinstance(previous_manifest, dict))
    year_fps: dict[int, dict] = {}
    if partition_col and dataset in PARTITION_INCREMENTAL_DATASETS:
        year_fps = _year_fingerprints(con, base_sql, partition_col)

    prev_parts: dict[tuple, dict] = {}
    if use_partition_inc:
        for p in previous_manifest.get("partitions", []) or []:
            if not isinstance(p, dict):
                continue
            key = tuple(sorted((p.get("key") or {}).items()))
            if key and isinstance(p.get("sourceFingerprint"), dict):
                prev_parts[key] = p

    watermark = None
    if spec.get("watermark_sql"):
        try:
            row = con.execute(spec["watermark_sql"]).fetchone()
            watermark = _format_value(row[0]) if row else None
        except Exception:
            watermark = None

    # 年分区的增量复用：未变化的旧分区硬链接复用，只重写变化/新增年份并剔除已删除年份。
    if use_partition_inc and prev_parts and year_fps:
        reused: dict[int, dict] = {}
        changed: list[int] = []
        for y in sorted(year_fps.keys()):
            key = (("year", y),)
            old = prev_parts.get(key)
            if (old is not None and _fp_equal(old.get("sourceFingerprint"), year_fps[y])
                    and _partition_file_ok(out, old)):
                reused[y] = old
            else:
                changed.append(y)
        current_keys = {(("year", y),) for y in year_fps}
        if not changed and len(reused) == len(year_fps) and set(prev_parts.keys()) == current_keys:
            manifest = copy.deepcopy(previous_manifest)
            manifest["generatedAt"] = _iso_now()
            manifest["watermark"] = watermark
            if source_fingerprint is not None:
                manifest["sourceFingerprint"] = source_fingerprint
            return manifest

        tmp_dir = out / f".tmp-{dataset}-{uuid.uuid4().hex[:8]}"
        tmp_dir.mkdir(parents=True, exist_ok=False)
        try:
            columns = [
                {"name": r[0], "type": r[1]}
                for r in con.execute(f"DESCRIBE {base_sql}").fetchall()
            ]
            partitions_by_year: dict[int, dict] = {}
            for y, old in reused.items():
                part_dir = tmp_dir / f"year={y}"
                part_file = part_dir / "part-00000.parquet"
                _link_or_copy(out / old["path"], part_file)
                item = copy.deepcopy(old)
                item["key"] = {"year": y}
                item["path"] = f"{dataset}/year={y}/part-00000.parquet"
                item["sourceFingerprint"] = year_fps[y]
                partitions_by_year[y] = item

            if changed:
                all_file = tmp_dir / "_all.parquet"
                # 变化年份较多时一次扫描写入临时 Parquet 再拆分；少量年份直接按年导出。
                if len(changed) >= 3:
                    con.execute(
                        f"COPY (SELECT *, year({partition_col}) AS year FROM ({base_sql}) q) "
                        f"TO {_quote_path(all_file)} (FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})")
                    all_path = all_file.resolve().as_posix()
                    for y in changed:
                        part_dir = tmp_dir / f"year={y}"
                        part_dir.mkdir(parents=True, exist_ok=True)
                        part_file = part_dir / "part-00000.parquet"
                        con.execute(
                            f"COPY (SELECT * EXCLUDE (year) FROM read_parquet(?) WHERE year = ?) "
                            f"TO {_quote_path(part_file)} (FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})",
                            [all_path, y])
                else:
                    for y in changed:
                        part_dir = tmp_dir / f"year={y}"
                        part_dir.mkdir(parents=True, exist_ok=True)
                        part_file = part_dir / "part-00000.parquet"
                        con.execute(
                            f"COPY (SELECT * EXCLUDE (year) FROM (SELECT *, year({partition_col}) "
                            f"AS year FROM ({base_sql}) q) t WHERE year = ?) "
                            f"TO {_quote_path(part_file)} (FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})",
                            [y])
                all_file.unlink(missing_ok=True)
                for y in changed:
                    part_file = tmp_dir / f"year={y}" / "part-00000.parquet"
                    partitions_by_year[y] = {
                        "key": {"year": y},
                        "path": f"{dataset}/year={y}/part-00000.parquet",
                        "rows": _parquet_rows(con, part_file),
                        "bytes": part_file.stat().st_size,
                        "sha256": _sha256_file(part_file),
                        "sourceFingerprint": year_fps.get(y),
                    }
            partitions = [partitions_by_year[y] for y in sorted(partitions_by_year)]
            now = _iso_now()
            manifest = {
                "dataset": dataset,
                "schemaVersion": LAYER_VERSION,
                "generatorVersion": GENERATOR_VERSION,
                "generatedAt": now,
                "status": "complete",
                "format": "parquet",
                "compression": PARQUET_COMPRESSION,
                "partitionBy": ["year"],
                "columns": columns,
                "watermark": watermark,
                "partitionCount": len(partitions),
                "rowCount": sum(p["rows"] for p in partitions),
                "sizeBytes": sum(p["bytes"] for p in partitions),
                "partitions": partitions,
            }
            if source_fingerprint is not None:
                manifest["sourceFingerprint"] = source_fingerprint
            _publish_dir(tmp_dir, out / dataset, dataset)
            return manifest
        except Exception:
            shutil.rmtree(tmp_dir, ignore_errors=True)
            raise

    # 全量/首次导出（或输出型/派生数据集变化）：保持原有单次扫描 + 按年拆分实现。
    tmp_dir = out / f".tmp-{dataset}-{uuid.uuid4().hex[:8]}"
    tmp_dir.mkdir(parents=True, exist_ok=False)
    try:
        columns = [
            {"name": r[0], "type": r[1]}
            for r in con.execute(f"DESCRIBE {base_sql}").fetchall()
        ]
        partitions: list[dict] = []
        all_file = tmp_dir / "_all.parquet"

        if partition_col:
            con.execute(
                f"COPY (SELECT *, year({partition_col}) AS year FROM ({base_sql}) q) "
                f"TO {_quote_path(all_file)} (FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})")
            years = [int(r[0]) for r in con.execute(
                "SELECT DISTINCT year FROM read_parquet(?) WHERE year IS NOT NULL ORDER BY 1",
                [str(all_file.resolve().as_posix())]).fetchall()]
            for year in years:
                part_dir = tmp_dir / f"year={year}"
                part_dir.mkdir(parents=True, exist_ok=True)
                part_file = part_dir / "part-00000.parquet"
                con.execute(
                    f"COPY (SELECT * EXCLUDE (year) FROM read_parquet(?) WHERE year = ?) "
                    f"TO {_quote_path(part_file)} (FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})",
                    [str(all_file.resolve().as_posix()), year])
                item = {
                    "key": {"year": year},
                    "path": f"{dataset}/year={year}/part-00000.parquet",
                    "rows": _parquet_rows(con, part_file),
                    "bytes": part_file.stat().st_size,
                    "sha256": _sha256_file(part_file),
                }
                if year in year_fps:
                    item["sourceFingerprint"] = year_fps[year]
                partitions.append(item)
            all_file.unlink(missing_ok=True)
        else:
            part_file = tmp_dir / "part-00000.parquet"
            con.execute(
                f"COPY ({base_sql}) TO {_quote_path(part_file)} "
                f"(FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})")
            partitions.append({
                "key": {},
                "path": f"{dataset}/part-00000.parquet",
                "rows": _parquet_rows(con, part_file),
                "bytes": part_file.stat().st_size,
                "sha256": _sha256_file(part_file),
            })

        now = _iso_now()
        manifest = {
            "dataset": dataset,
            "schemaVersion": LAYER_VERSION,
            "generatorVersion": GENERATOR_VERSION,
            "generatedAt": now,
            "status": "complete",
            "format": "parquet",
            "compression": PARQUET_COMPRESSION,
            "partitionBy": ["year"] if partition_col else [],
            "columns": columns,
            "watermark": watermark,
            "partitionCount": len(partitions),
            "rowCount": sum(p["rows"] for p in partitions),
            "sizeBytes": sum(p["bytes"] for p in partitions),
            "partitions": partitions,
        }
        if source_fingerprint is not None:
            manifest["sourceFingerprint"] = source_fingerprint

        _publish_dir(tmp_dir, out / dataset, dataset)
        return manifest
    except Exception:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        raise

def _safe_path_value(value) -> str:
    if isinstance(value, int):
        return str(value)
    return re.sub(r"[^A-Za-z0-9._-]", "_", str(value))


def _parquet_partitions_manifest(con, out: Path, dataset: str, select_sql: str,
                                 partition_cols: list[str], watermark_sql: str | None = None,
                                 source_files: int | None = None,
                                 source_fingerprint: dict | None = None,
                                 previous_manifest: dict | None = None,
                                 incremental: bool = True) -> dict:
    """通用分区导出：select_sql 输出需包含全部 partition_cols 列，其余列写入 Parquet。"""
    tmp_dir = out / f".tmp-{dataset}-{uuid.uuid4().hex[:8]}"
    tmp_dir.mkdir(parents=True, exist_ok=False)
    try:
        desc = con.execute(f"DESCRIBE {select_sql}").fetchall()
        columns = [{"name": r[0], "type": r[1]} for r in desc if r[0] not in partition_cols]
        all_file = tmp_dir / "_all.parquet"
        con.execute(
            f"COPY ({select_sql}) TO {_quote_path(all_file)} "
            f"(FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})")
        all_path = all_file.resolve().as_posix()
        cols_sql = ", ".join(partition_cols)

        prev_parts: dict[tuple, dict] = {}
        if incremental and isinstance(previous_manifest, dict):
            for p in previous_manifest.get("partitions", []) or []:
                if not isinstance(p, dict):
                    continue
                key = tuple(sorted((p.get("key") or {}).items()))
                if key and isinstance(p.get("sourceFingerprint"), dict):
                    prev_parts[key] = p

        if partition_cols:
            fp_rows = con.execute(
                f"SELECT {cols_sql}, CAST(COUNT(*) AS VARCHAR) AS rows,"
                f" CAST(SUM(CAST(hash(t) AS HUGEINT)) AS VARCHAR) AS extra"
                f" FROM read_parquet(?) t GROUP BY {cols_sql} ORDER BY {cols_sql}",
                [all_path]).fetchall()
            combos = [(tuple(row[:len(partition_cols)]), {
                "rows": row[-2], "watermark": None, "extra": row[-1]
            }) for row in fp_rows]
        else:
            agg = con.execute(
                "SELECT CAST(COUNT(*) AS VARCHAR), "
                "CAST(SUM(CAST(hash(t) AS HUGEINT)) AS VARCHAR) "
                "FROM read_parquet(?) t", [all_path]).fetchone()
            combos = [((), {"rows": agg[0], "watermark": None, "extra": agg[1]})]

        partitions: list[dict] = []
        for vals, fp in combos:
            key = {}
            path_parts = []
            for col, val in zip(partition_cols, vals):
                if isinstance(val, int):
                    key[col] = int(val)
                else:
                    key[col] = str(val)
                path_parts.append(f"{col}={_safe_path_value(val)}")
            part_dir = tmp_dir.joinpath(*path_parts) if path_parts else tmp_dir
            part_dir.mkdir(parents=True, exist_ok=True)
            part_file = part_dir / "part-00000.parquet"
            rel_parts = [dataset] + path_parts + ["part-00000.parquet"]
            key_tuple = tuple(sorted(key.items()))
            old = prev_parts.get(key_tuple)
            if (old is not None and _fp_equal(old.get("sourceFingerprint"), fp)
                    and _partition_file_ok(out, old)):
                _link_or_copy(out / old["path"], part_file)
                item = copy.deepcopy(old)
                item["key"] = key
                item["path"] = "/".join(rel_parts)
                item["sourceFingerprint"] = fp
                partitions.append(item)
                continue
            if partition_cols:
                where = " AND ".join(f"{c} = ?" for c in partition_cols)
                con.execute(
                    f"COPY (SELECT * EXCLUDE ({cols_sql}) FROM read_parquet(?) WHERE {where}) "
                    f"TO {_quote_path(part_file)} "
                    f"(FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})",
                    [all_path, *vals])
            else:
                con.execute(
                    f"COPY (SELECT * FROM read_parquet(?)) TO {_quote_path(part_file)} "
                    f"(FORMAT PARQUET, COMPRESSION {PARQUET_COMPRESSION})",
                    [all_path])
            partitions.append({
                "key": key,
                "path": "/".join(rel_parts),
                "rows": _parquet_rows(con, part_file),
                "bytes": part_file.stat().st_size,
                "sha256": _sha256_file(part_file),
                "sourceFingerprint": fp,
            })
        all_file.unlink(missing_ok=True)

        watermark = None
        if watermark_sql:
            try:
                row = con.execute(watermark_sql).fetchone()
                watermark = _format_value(row[0]) if row else None
            except Exception:
                watermark = None
        now = _iso_now()
        manifest = {
            "dataset": dataset,
            "schemaVersion": LAYER_VERSION,
            "generatorVersion": GENERATOR_VERSION,
            "generatedAt": now,
            "status": "complete",
            "format": "parquet",
            "compression": PARQUET_COMPRESSION,
            "partitionBy": list(partition_cols),
            "columns": columns,
            "watermark": watermark,
            "partitionCount": len(partitions),
            "rowCount": sum(p["rows"] for p in partitions),
            "sizeBytes": sum(p["bytes"] for p in partitions),
            "partitions": partitions,
        }
        if source_files is not None:
            manifest["sourceFiles"] = source_files
        if source_fingerprint is not None:
            manifest["sourceFingerprint"] = source_fingerprint

        _publish_dir(tmp_dir, out / dataset, dataset)
        return manifest
    except Exception:
        shutil.rmtree(tmp_dir, ignore_errors=True)
        raise

def _factor_panel_files(outputs: Path) -> list[Path]:
    root = outputs / "factor-panel"
    if not root.is_dir():
        return []
    out = []
    for p in root.rglob("*.jsonl.gz"):
        rel = p.relative_to(root).parts
        if len(rel) != 4:
            continue
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", rel[3][:-len(".jsonl.gz")]):
            continue
        out.append(p)
    return sorted(out)


def _export_factor_panel(con, outputs: Path, out: Path,
                         files: list[Path] | None = None,
                         previous_manifest: dict | None = None,
                         source_fingerprint: dict | None = None,
                         incremental: bool = True) -> dict | None:
    files = files if files is not None else _factor_panel_files(outputs)
    if not files:
        return None
    glob_path = (outputs / "factor-panel" / "**" / "*.jsonl.gz").as_posix()
    path_re = "/factor-panel/([^/]+)/([^/]+)/([^/]+)/([0-9]{4}-[0-9]{2}-[0-9]{2})[.]jsonl[.]gz$"
    available = {
        r[0] for r in con.execute(
            f"DESCRIBE SELECT * FROM read_json_auto({_sql_literal(glob_path)}, "
            f"filename=true, union_by_name=true)").fetchall()
    }
    optional_bool = ["lq", "st", "bse", "vg", "mg", "m20v"]
    optional_num = ["m20"]
    optional_date = ["m20s"]
    optional_text = ["growthReason"]

    def panel_expr(col):
        if col == "c":
            return "CAST(c AS VARCHAR) AS c" if "c" in available else "CAST(NULL AS VARCHAR) AS c"
        if col == "f":
            return "f AS f" if "f" in available else "NULL AS f"
        if col in optional_bool:
            return (f"CAST({col} AS BOOLEAN) AS {col}" if col in available
                    else f"CAST(NULL AS BOOLEAN) AS {col}")
        if col in optional_num:
            return (f"CAST({col} AS DOUBLE) AS {col}" if col in available
                    else f"CAST(NULL AS DOUBLE) AS {col}")
        if col in optional_date:
            return (f"CAST({col} AS DATE) AS {col}" if col in available
                    else f"CAST(NULL AS DATE) AS {col}")
        if col in optional_text:
            return (f"CAST({col} AS VARCHAR) AS {col}" if col in available
                    else f"CAST(NULL AS VARCHAR) AS {col}")
        return f"CAST(NULL AS VARCHAR) AS {col}"

    cols = ["c", "f", "lq", "st", "bse", "vg", "mg", "m20v", "m20", "m20s", "growthReason"]
    raw_fields = ",\n                   ".join(panel_expr(c) for c in cols)
    meta_fields = ", ".join(cols)
    sql = f"""
        WITH raw AS (
            SELECT replace(filename, chr(92), '/') AS norm,
                   {raw_fields}
            FROM read_json_auto({_sql_literal(glob_path)}, filename=true, union_by_name=true)
        ), meta AS (
            SELECT regexp_extract(norm, {_sql_literal(path_re)}, 1) AS panel_version,
                   regexp_extract(norm, {_sql_literal(path_re)}, 2) AS lag,
                   regexp_extract(norm, {_sql_literal(path_re)}, 3) AS revision,
                   regexp_extract(norm, {_sql_literal(path_re)}, 4) AS trade_date,
                   {meta_fields}
            FROM raw
        )
        SELECT panel_version, lag, revision,
               CAST(trade_date AS DATE) AS trade_date,
               CAST(year(CAST(trade_date AS DATE)) AS INTEGER) AS year,
               CAST(c AS VARCHAR) AS code,
               CAST(lq AS BOOLEAN) AS lq, CAST(st AS BOOLEAN) AS st,
               CAST(bse AS BOOLEAN) AS bse, CAST(vg AS BOOLEAN) AS vg,
               CAST(mg AS BOOLEAN) AS mg, CAST(m20v AS BOOLEAN) AS m20v,
               CAST(m20 AS DOUBLE) AS m20,
               CAST(m20s AS DATE) AS m20s,
               CAST(growthReason AS VARCHAR) AS growthReason,
               f AS factors
        FROM meta
        WHERE panel_version <> '' AND trade_date <> ''
    """
    wm_sql = ("SELECT MAX(CAST(regexp_extract(replace(filename, chr(92), '/'), "
              f"{_sql_literal(path_re)}, 4) AS DATE)) FROM read_json_auto("
              f"{_sql_literal(glob_path)}, filename=true, union_by_name=true)")
    return _parquet_partitions_manifest(
        con, out, "factor_panel", sql,
        ["panel_version", "lag", "revision", "year"],
        watermark_sql=wm_sql, source_files=len(files),
        source_fingerprint=source_fingerprint,
        previous_manifest=previous_manifest,
        incremental=incremental)


def _score_cache_files(outputs: Path) -> list[Path]:
    root = outputs / "score-cache"
    if not root.is_dir():
        return []
    return [p for p in sorted(root.glob("*.jsonl"))
            if re.fullmatch(r".+_v\d+_.+_\d{4}-\d{2}-\d{2}\.jsonl", p.name)]


def _export_score_cache(con, outputs: Path, out: Path,
                        files: list[Path] | None = None,
                        previous_manifest: dict | None = None,
                        source_fingerprint: dict | None = None,
                        incremental: bool = True) -> dict | None:
    root = outputs / "score-cache"
    if not root.is_dir():
        return None
    files = files if files is not None else _score_cache_files(outputs)
    if not files:
        return None
    custom_dir = root / "custom"
    if custom_dir.is_dir() and any(custom_dir.glob("*.jsonl")):
        print("[analytics-export] note: score-cache/custom/*.jsonl 未纳入 v1 导出"
              "（文件名不含日期，无法按日期分区）", file=sys.stderr)
    glob_path = (root / "*.jsonl").as_posix()
    name_re = "/([^/]+)_(v[0-9]+)_(.+)_([0-9]{4}-[0-9]{2}-[0-9]{2})[.]jsonl$"
    available = {
        r[0] for r in con.execute(
            f"DESCRIBE SELECT * FROM read_json_auto({_sql_literal(glob_path)}, "
            f"filename=true, union_by_name=true)").fetchall()
    }
    text_cols = ["code", "name", "industry"]
    num_cols = ["techScore", "fundamentalScore", "sentimentScore", "flowScore",
                "valueScore", "momentumScore", "garpScore", "valuationScore",
                "roadmapStage", "aiguScore", "entryTimingScore"]
    json_cols = [("valuationFactors", "valuationFactorsJson"),
                 ("scoreCoverage", "scoreCoverageJson"),
                 ("missingFactors", "missingFactorsJson"),
                 ("factorContributions", "factorContributionsJson")]
    def raw_expr(col, cast_type):
        if col in available:
            return f"CAST({col} AS {cast_type}) AS {col}"
        return f"CAST(NULL AS {cast_type}) AS {col}"
    def raw_json_expr(col, alias):
        if col in available:
            return f"CAST(to_json({col}) AS VARCHAR) AS {alias}"
        return f"CAST(NULL AS VARCHAR) AS {alias}"
    raw_fields = ",\n                   ".join(
        [raw_expr(c, "VARCHAR") for c in text_cols]
        + [raw_expr(c, "DOUBLE") for c in num_cols]
        + [raw_json_expr(c, a) for c, a in json_cols])
    meta_fields = ", ".join(text_cols + num_cols + [a for _, a in json_cols])
    final_fields = ",\n               ".join(
        [f"CAST({c} AS VARCHAR) AS {c}" for c in text_cols]
        + [f"CAST({c} AS DOUBLE) AS {c}" for c in num_cols]
        + [f"CAST({a} AS VARCHAR) AS {a}" for _, a in json_cols])
    sql = f"""
        WITH raw AS (
            SELECT replace(filename, chr(92), '/') AS norm,
                   {raw_fields}
            FROM read_json_auto({_sql_literal(glob_path)}, filename=true, union_by_name=true)
        ), meta AS (
            SELECT regexp_extract(norm, {_sql_literal(name_re)}, 1) AS strategy_id,
                   regexp_extract(norm, {_sql_literal(name_re)}, 2) AS cache_version,
                   regexp_extract(norm, {_sql_literal(name_re)}, 3) AS rest,
                   regexp_extract(norm, {_sql_literal(name_re)}, 4) AS trade_date,
                   {meta_fields}
            FROM raw
        )
        SELECT strategy_id, cache_version,
               split_part(rest, '_', 1) AS profile_fp,
               CASE WHEN strpos(rest, '_') = 0 THEN 'base'
                    ELSE substr(rest, strpos(rest, '_') + 1) END AS cache_variant,
               CAST(trade_date AS DATE) AS trade_date,
               CAST(year(CAST(trade_date AS DATE)) AS INTEGER) AS year,
               {final_fields}
        FROM meta
        WHERE strategy_id <> '' AND cache_version <> '' AND trade_date <> ''
    """
    wm_sql = ("SELECT MAX(CAST(regexp_extract(replace(filename, chr(92), '/'), "
              f"{_sql_literal(name_re)}, 4) AS DATE)) FROM read_json_auto("
              f"{_sql_literal(glob_path)}, filename=true, union_by_name=true)")
    return _parquet_partitions_manifest(
        con, out, "score_cache", sql,
        ["strategy_id", "cache_version", "profile_fp", "cache_variant", "year"],
        watermark_sql=wm_sql, source_files=len(files),
        source_fingerprint=source_fingerprint,
        previous_manifest=previous_manifest,
        incremental=incremental)


def _custom_panel_files(factors_root: Path) -> list[Path]:
    """自定义因子面板文件：factors/values/panels/<64hex>/<YYYY-MM-DD>.json。"""
    panels = factors_root / "values" / "panels"
    if not panels.is_dir():
        return []
    out = []
    try:
        for key_dir in panels.iterdir():
            if not key_dir.is_dir() or not re.fullmatch(r"[0-9a-f]{64}", key_dir.name):
                continue
            for p in key_dir.glob("*.json"):
                if not re.fullmatch(r"\d{4}-\d{2}-\d{2}[.]json", p.name):
                    continue
                try:
                    # 日期合法性校验（与 CustomFactorPanelStore.validDate 一致）
                    import datetime as _dt
                    _dt.date.fromisoformat(p.name[:-5])
                except ValueError:
                    continue
                out.append(p)
    except OSError:
        return []
    return sorted(out)


def _export_custom_factor_panel(con, factors_root: Path, out: Path,
                                files: list[Path] | None = None,
                                previous_manifest: dict | None = None,
                                source_fingerprint: dict | None = None,
                                incremental: bool = True) -> dict | None:
    files = files if files is not None else _custom_panel_files(factors_root)
    if not files:
        return None
    import tempfile
    with tempfile.TemporaryDirectory(prefix="custom-panel-export-") as tmp:
        ndjson = Path(tmp) / "rows.jsonl"
        n = 0
        with ndjson.open("w", encoding="utf-8") as fh:
            for p in files:
                key = p.parent.name
                day = p.name[:-5]
                try:
                    raw = json.loads(p.read_text(encoding="utf-8"))
                except Exception as e:
                    print(f"[analytics-export] skip bad custom panel {p}: {e}", file=sys.stderr)
                    continue
                if not isinstance(raw, dict):
                    continue
                for code, score in raw.items():
                    if not isinstance(code, str) or not isinstance(score, (int, float)):
                        continue
                    if not math.isfinite(float(score)):
                        continue
                    fh.write(json.dumps({
                        "panel_key": key, "trade_date": day, "year": int(day[:4]),
                        "code": code, "score": float(score),
                    }, ensure_ascii=False) + "\n")
                    n += 1
        if n == 0:
            return None
        literal = _sql_literal(ndjson.resolve().as_posix())
        select_sql = (
            "SELECT panel_key, CAST(trade_date AS DATE) AS trade_date,"
            " CAST(year AS INTEGER) AS year, code, CAST(score AS DOUBLE) AS score"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        wm_sql = (
            "SELECT MAX(CAST(trade_date AS DATE))"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        return _parquet_partitions_manifest(
            con, out, "custom_factor_panel", select_sql, ["panel_key", "year"],
            watermark_sql=wm_sql, source_files=len(files),
            source_fingerprint=source_fingerprint,
            previous_manifest=previous_manifest,
            incremental=incremental)


def _diagnosis_memory_files(memory_root: Path) -> list[Path]:
    """诊断复盘记忆源文件：memory/*.json（当前每票每风格条目）+ calibration-history.jsonl。"""
    if not memory_root.is_dir():
        return []
    out = []
    try:
        for p in memory_root.iterdir():
            if not p.is_file() or p.name.startswith("."):
                continue
            if p.suffix == ".json" or p.name == "calibration-history.jsonl":
                out.append(p)
    except OSError:
        return []
    return sorted(out)


def _pct_value(raw) -> float | None:
    if raw is None:
        return None
    try:
        text = str(raw).strip().replace("%", "").replace("+", "")
        value = float(text)
        return value if math.isfinite(value) else None
    except (TypeError, ValueError):
        return None


def _export_diagnosis_outcomes(con, out: Path, files: list[Path] | None = None,
                               previous_manifest: dict | None = None,
                               source_fingerprint: dict | None = None,
                               incremental: bool = True) -> dict | None:
    """导出 resolved 的诊断 outcome 账本（校准用）；pending 不进入 outcome。"""
    files = files if files is not None else _diagnosis_memory_files(home_dir() / "diagnosis" / "memory")
    if not files:
        return None
    import tempfile
    with tempfile.TemporaryDirectory(prefix="diagnosis-outcomes-export-") as tmp:
        ndjson = Path(tmp) / "rows.jsonl"
        seen = set()
        n = 0
        with ndjson.open("w", encoding="utf-8") as fh:
            for p in files:
                try:
                    if p.name == "calibration-history.jsonl":
                        raws = [json.loads(x) for x in p.read_text(encoding="utf-8").splitlines() if x.strip()]
                    else:
                        obj = json.loads(p.read_text(encoding="utf-8"))
                        raws = [obj] if isinstance(obj, dict) else []
                except Exception as e:
                    print(f"[analytics-export] skip bad diagnosis memory {p}: {e}", file=sys.stderr)
                    continue
                for r in raws:
                    if not isinstance(r, dict) or r.get("pending") is True:
                        continue
                    ticker = r.get("ticker")
                    date = r.get("date")
                    if not isinstance(ticker, str) or not isinstance(date, str):
                        continue
                    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", date):
                        continue
                    style = r.get("investStyle") or ""
                    decision = str(r.get("decision") or "").upper()
                    raw_return = r.get("rawReturn")
                    key = (ticker, style, date, decision, raw_return)
                    if key in seen:
                        continue
                    seen.add(key)
                    raw_pct = _pct_value(raw_return)
                    alpha_pct = _pct_value(r.get("alphaReturn"))
                    direction = "long" if decision in ("BUY", "OVERWEIGHT") else (
                        "short" if decision in ("SELL", "UNDERWEIGHT") else "hold")
                    hit = None
                    if raw_pct is not None and direction == "long":
                        hit = raw_pct > 0
                    elif raw_pct is not None and direction == "short":
                        hit = raw_pct < 0
                    days_m = re.search(r"\d+", str(r.get("holdingDays") or ""))
                    fh.write(json.dumps({
                        "ticker": ticker, "invest_style": style,
                        "market": r.get("market"), "date": date,
                        "year": int(date[:4]), "decision": decision,
                        "direction": direction,
                        "confidence": r.get("confidence"), "position": r.get("position"),
                        "raw_return_pct": raw_pct, "alpha_return_pct": alpha_pct,
                        "direction_hit": hit,
                        "holding_days": int(days_m.group()) if days_m else None,
                    }, ensure_ascii=False) + "\n")
                    n += 1
        if n == 0:
            return None
        literal = _sql_literal(ndjson.resolve().as_posix())
        select_sql = (
            "SELECT CAST(ticker AS VARCHAR) AS ticker,"
            " CAST(invest_style AS VARCHAR) AS invest_style,"
            " CAST(market AS VARCHAR) AS market, CAST(date AS DATE) AS date,"
            " CAST(year AS INTEGER) AS year, CAST(decision AS VARCHAR) AS decision,"
            " CAST(direction AS VARCHAR) AS direction,"
            " TRY_CAST(confidence AS INTEGER) AS confidence,"
            " TRY_CAST(position AS INTEGER) AS position,"
            " TRY_CAST(raw_return_pct AS DOUBLE) AS raw_return_pct,"
            " TRY_CAST(alpha_return_pct AS DOUBLE) AS alpha_return_pct,"
            " TRY_CAST(direction_hit AS BOOLEAN) AS direction_hit,"
            " TRY_CAST(holding_days AS INTEGER) AS holding_days"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        wm_sql = (
            "SELECT MAX(CAST(date AS DATE))"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        return _parquet_partitions_manifest(
            con, out, "diagnosis_outcomes", select_sql, ["year"],
            watermark_sql=wm_sql, source_files=len(files),
            source_fingerprint=source_fingerprint,
            previous_manifest=previous_manifest,
            incremental=incremental)


MINUTE_PERIODS = {"m1", "m5", "m15", "m30", "m60"}


def _minute_files(minute_root: Path) -> list[Path]:
    """分钟线源文件：store/minute/{period}/{code}/{YYYY-MM-DD}.jsonl.gz。"""
    if not minute_root.is_dir():
        return []
    out = []
    try:
        for pdir in minute_root.iterdir():
            if not pdir.is_dir() or pdir.name not in MINUTE_PERIODS:
                continue
            for cdir in pdir.iterdir():
                if not cdir.is_dir():
                    continue
                for p in cdir.glob("*.jsonl.gz"):
                    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}[.]jsonl[.]gz$", p.name):
                        continue
                    out.append(p)
    except OSError:
        return []
    return sorted(out)


def _export_minute_bars(con, minute_root: Path, out: Path,
                        files: list[Path] | None = None,
                        previous_manifest: dict | None = None,
                        source_fingerprint: dict | None = None,
                        incremental: bool = True) -> dict | None:
    files = files if files is not None else _minute_files(minute_root)
    if not files:
        return None
    import gzip
    import tempfile
    with tempfile.TemporaryDirectory(prefix="minute-export-") as tmp:
        ndjson = Path(tmp) / "rows.jsonl"
        n = 0
        with ndjson.open("w", encoding="utf-8") as fh:
            for p in files:
                rel = p.relative_to(minute_root)
                period = rel.parts[0]
                code = rel.parts[1]
                day = p.name[:-len(".jsonl.gz")]
                try:
                    with gzip.open(p, "rt", encoding="utf-8") as gz:
                        for line in gz:
                            if not line.strip():
                                continue
                            try:
                                o = json.loads(line)
                                t = str(o.get("t") or "")
                                if len(t) < 5:
                                    continue
                                op, hi, lo, cl = (float(o.get(k)) for k in ("o", "h", "l", "c"))
                                vol = int(o.get("v") or 0)
                                turnover = float(o.get("to") or 0.0)
                                fh.write(json.dumps({
                                    "period": period, "code": code, "trade_date": day,
                                    "year": int(day[:4]), "time": t[:5],
                                    "open": op, "high": hi, "low": lo, "close": cl,
                                    "volume": vol, "turnover_pct": turnover,
                                }, ensure_ascii=False) + "\n")
                                n += 1
                            except Exception:
                                continue
                except Exception as e:
                    print(f"[analytics-export] skip bad minute file {p}: {e}", file=sys.stderr)
                    continue
        if n == 0:
            return None
        literal = _sql_literal(ndjson.resolve().as_posix())
        select_sql = (
            "SELECT period, code, CAST(trade_date AS DATE) AS trade_date,"
            " CAST(year AS INTEGER) AS year,"
            " CAST(time AS VARCHAR) AS time,"
            " CAST(open AS DOUBLE) AS open,"
            " CAST(high AS DOUBLE) AS high, CAST(low AS DOUBLE) AS low,"
            " CAST(close AS DOUBLE) AS close, CAST(volume AS BIGINT) AS volume,"
            " CAST(turnover_pct AS DOUBLE) AS turnover_pct"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        wm_sql = (
            "SELECT MAX(CAST(trade_date AS DATE))"
            f" FROM read_json_auto({literal}, format='newline_delimited')"
        )
        return _parquet_partitions_manifest(
            con, out, "minute_bars", select_sql, ["period", "year"],
            watermark_sql=wm_sql, source_files=len(files),
            source_fingerprint=source_fingerprint,
            previous_manifest=previous_manifest,
            incremental=incremental)


def _assert_raw_kline(db: Path, tables: set[str]) -> None:
    """P0：分析层只接受 raw（adjust=NONE）日线；存量 QFQ/HFQ 双轨行会让查询侧二次复权。"""
    if "kline_daily" not in tables:
        return
    con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    try:
        cols = {r[1] for r in con.execute("PRAGMA table_info(kline_daily)").fetchall()}
        if "adjust" not in cols:
            return
        bad = con.execute(
            "SELECT COUNT(*) FROM kline_daily "
            "WHERE adjust IS NOT NULL AND adjust <> 'NONE'").fetchone()[0]
        if not bad:
            return
        sample = con.execute(
            "SELECT code, trade_date, adjust FROM kline_daily "
            "WHERE adjust IS NOT NULL AND adjust <> 'NONE' "
            "ORDER BY code, trade_date LIMIT 5").fetchall()
        sample_text = ", ".join(f"{c}@{d}={a}" for c, d, a in sample)
        raise RuntimeError(
            "分析层拒绝导出：kline_daily 含 "
            f"{bad} 条非 NONE adjust 行（存量双轨口径；样例：{sample_text}）。"
            "导出层只允许 raw NONE；请先重采集/清理存量 QFQ/HFQ 行（或确认 KLineStore"
            " 的 hasAdjust 双轨迁移完成）后再导出。旧 manifest/Parquet 未被修改。")
    finally:
        con.close()


def export(db: Path, out: Path, datasets: list[str] | None = None,
           threads: int = 4, memory_limit: str = "2GB",
           outputs: Path | None = None, incremental: bool = True) -> dict:
    """执行导出，返回更新后的全局 manifest。"""
    if not db.is_file():
        raise FileNotFoundError(f"market.db 不存在: {db}")
    outputs = outputs or outputs_dir()
    selected = datasets or DEFAULT_DATASETS
    unknown = [d for d in selected if d not in DATASETS and d not in OUTPUT_DATASETS]
    if unknown:
        raise ValueError(f"未知数据集: {', '.join(unknown)}")
    out.mkdir(parents=True, exist_ok=True)
    _recover_orphaned_publish_dirs(out)
    _ensure_revision_tracking(db)
    tables = _source_tables(db)
    kline_dependent = {"kline_daily", "kline_weekly", "kline_monthly", "trading_calendar"}
    if any(name in kline_dependent for name in selected):
        _assert_raw_kline(db, tables)
    fingerprints = _source_fingerprints(db)

    import duckdb
    con = duckdb.connect()
    try:
        try:
            con.execute(f"SET threads = {max(1, int(threads))}")
            con.execute(f"SET memory_limit = {_sql_literal(memory_limit)}")
        except Exception:
            pass
        con.execute(f"ATTACH {_quote_path(db)} AS src (TYPE sqlite, READ_ONLY)")
        manifest_dir = out / "_manifest"
        manifest_dir.mkdir(parents=True, exist_ok=True)

        global_path = out / "manifest.json"
        previous = {}
        if global_path.is_file():
            try:
                previous = json.loads(global_path.read_text(encoding="utf-8"))
            except Exception:
                previous = {}
        entries = dict(previous.get("datasets", {}))

        for name in selected:
            skipped = False
            if name in OUTPUT_DATASETS:
                if name == "factor_panel":
                    files = _factor_panel_files(outputs)
                    base = outputs / "factor-panel"
                    date_re = re.compile(r"(\d{4}-\d{2}-\d{2})[.]jsonl[.]gz$")
                elif name == "score_cache":
                    files = _score_cache_files(outputs)
                    base = outputs / "score-cache"
                    date_re = re.compile(r"_(\d{4}-\d{2}-\d{2})[.]jsonl$")
                elif name == "custom_factor_panel":
                    factors_root = factors_dir()
                    files = _custom_panel_files(factors_root)
                    base = factors_root / "values" / "panels"
                    date_re = re.compile(r"(\d{4}-\d{2}-\d{2})[.]json$")
                elif name == "diagnosis_outcomes":
                    memory_root = home_dir() / "diagnosis" / "memory"
                    files = _diagnosis_memory_files(memory_root)
                    base = memory_root
                    date_re = re.compile(r"(?!x)x")
                else:
                    minute_root = data_root() / "store" / "minute"
                    files = _minute_files(minute_root)
                    base = minute_root
                    date_re = re.compile(r"(\d{4}-\d{2}-\d{2})[.]jsonl[.]gz$")
                if not files:
                    print(f"[analytics-export] skip {name}: 源文件缺失", file=sys.stderr)
                    continue
                prev_manifest = _read_json_file(manifest_dir / f"{name}.json")
                current_fp = _file_inventory_fingerprint(files, base, date_re)
                if (incremental and prev_manifest is not None
                        and _fp_equal(prev_manifest.get("sourceFingerprint"), current_fp)
                        and _manifest_files_valid(out, prev_manifest)):
                    ds_manifest = prev_manifest
                    skipped = True
                elif name == "factor_panel":
                    ds_manifest = _export_factor_panel(
                        con, outputs, out, files=files, previous_manifest=prev_manifest,
                        source_fingerprint=current_fp, incremental=incremental)
                elif name == "score_cache":
                    ds_manifest = _export_score_cache(
                        con, outputs, out, files=files, previous_manifest=prev_manifest,
                        source_fingerprint=current_fp, incremental=incremental)
                elif name == "custom_factor_panel":
                    ds_manifest = _export_custom_factor_panel(
                        con, factors_root, out, files=files, previous_manifest=prev_manifest,
                        source_fingerprint=current_fp, incremental=incremental)
                elif name == "diagnosis_outcomes":
                    ds_manifest = _export_diagnosis_outcomes(
                        con, out, files=files, previous_manifest=prev_manifest,
                        source_fingerprint=current_fp, incremental=incremental)
                else:
                    ds_manifest = _export_minute_bars(
                        con, minute_root, out, files=files, previous_manifest=prev_manifest,
                        source_fingerprint=current_fp, incremental=incremental)
                if ds_manifest is None:
                    print(f"[analytics-export] skip {name}: 源文件缺失/无有效行", file=sys.stderr)
                    continue
            else:
                spec = DATASETS[name]
                # trading_calendar / 周月线由 kline_daily 派生
                needed = "kline_daily" if name in ("trading_calendar", "kline_weekly", "kline_monthly") else name
                if needed not in tables:
                    print(f"[analytics-export] skip {name}: 源表 {needed} 不存在", file=sys.stderr)
                    continue
                prev_manifest = _read_json_file(manifest_dir / f"{name}.json")
                current_fp = fingerprints.get(name)
                if (incremental and current_fp is not None and prev_manifest is not None
                        and _fp_equal(prev_manifest.get("sourceFingerprint"), current_fp)
                        and _manifest_files_valid(out, prev_manifest)):
                    ds_manifest = prev_manifest
                    skipped = True
                else:
                    ds_manifest = _export_dataset(
                        con, db, out, name, spec, current_fp,
                        previous_manifest=prev_manifest, incremental=incremental)
            if skipped:
                print(f"[analytics-export] skip {name}: unchanged "
                      f"(rows={ds_manifest['rowCount']} watermark={ds_manifest['watermark']})")
            else:
                _atomic_write_json(manifest_dir / f"{name}.json", ds_manifest)
                print(f"[analytics-export] {name}: rows={ds_manifest['rowCount']} "
                      f"partitions={ds_manifest['partitionCount']} "
                      f"bytes={ds_manifest['sizeBytes']} watermark={ds_manifest['watermark']}")
            entries[name] = {
                "status": ds_manifest["status"],
                "manifest": f"_manifest/{name}.json",
                "rowCount": ds_manifest["rowCount"],
                "partitionCount": ds_manifest["partitionCount"],
                "watermark": ds_manifest["watermark"],
                "generatedAt": ds_manifest["generatedAt"],
            }

        stat = db.stat()
        global_manifest = {
            "format": "free-harness-analytics",
            "layerVersion": LAYER_VERSION,
            "generatorVersion": GENERATOR_VERSION,
            "generatedAt": _iso_now(),
            "source": {
                "db": db.name,
                "sizeBytes": stat.st_size,
                "mtime": datetime.fromtimestamp(stat.st_mtime, timezone.utc)
                    .strftime("%Y-%m-%dT%H:%M:%SZ"),
                "signals": _source_signals(db, tables),
            },
            "datasets": entries,
        }
        _atomic_write_json(global_path, global_manifest)
        return global_manifest
    finally:
        con.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="market.db → Parquet 分区 + manifest（DuckDB 分析层）")
    parser.add_argument("--db", default=None, help="源 market.db（默认按 DataLayout 解析）")
    parser.add_argument("--out", default=None, help="分析层目录（默认 <DATA_DIR>/analytics/v1）")
    parser.add_argument("--outputs", default=None,
                        help="outputs 根目录（因子面板/评分缓存，默认 DataLayout.outputsDir()）")
    parser.add_argument("--datasets", default=None,
                        help="逗号分隔的数据集（默认全部）；可选: " + ",".join(DEFAULT_DATASETS))
    parser.add_argument("--threads", type=int, default=4)
    parser.add_argument("--memory-limit", default="2GB")
    parser.add_argument("--full", action="store_true",
                        help="禁用增量复用，强制全量重建所有数据集/分区")
    args = parser.parse_args(argv)

    db = Path(args.db) if args.db else market_db()
    out = Path(args.out) if args.out else (app_data_dir() / "analytics" / "v1")
    datasets = [d.strip() for d in args.datasets.split(",") if d.strip()] if args.datasets else None
    outputs = Path(args.outputs) if args.outputs else outputs_dir()
    manifest = export(db, out, datasets, args.threads, args.memory_limit, outputs,
                      incremental=not args.full)
    print(json.dumps({
        "out": str(out),
        "datasets": {k: v["rowCount"] for k, v in manifest["datasets"].items()},
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
