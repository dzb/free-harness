#!/usr/bin/env python3
"""研究脚本的 Parquet 分析层只读访问（DuckDB）。

优先级：`<appDataDir>/analytics/v1`（或 `HARNESS_ANALYTICS_DIR`）存在且包含对应
数据集 Parquet 时使用；缺失/异常返回 None，由调用方回退原有 SQLite / JSONL / gz 路径。
不改变 SQLite 真源地位；导出脚本 `scripts/analytics_export.py` 重建分析层。
"""
from __future__ import annotations

import hashlib
import json
import os
import sqlite3
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from harness_layout import analytics_dir, data_root, factors_dir, market_db, runtime_dir  # noqa: E402

_conn = None
_conn_root = None
_selected_panel_key = None
_validation_cache: dict[tuple[str, str], str | None] = {}

_REVISION_TABLE = "analytics_source_revision"
_REVISION_ALIASES = {"trading_calendar": "kline_daily"}
_OUTPUT_DATASETS = ("factor_panel", "score_cache", "custom_factor_panel", "minute_bars")


def reset_cache() -> None:
    """清空校验/面板选择缓存（测试或 manifest 更新后重新校验）。"""
    global _selected_panel_key
    _validation_cache.clear()
    _selected_panel_key = None


def analytics_root() -> Path:
    return analytics_dir()


def _has_manifest(root: Path) -> bool:
    return (root / "manifest.json").is_file()


def _fp_row(row):
    if row is None:
        return None
    return {"rows": row[0], "watermark": row[1], "extra": row[2]}


def _current_output_source_fingerprint(dataset: str):
    """输出型数据集（factor_panel/score_cache）的源文件清单指纹（与 analytics_export.py 同算法）。"""
    outputs = data_root() / "outputs"
    if dataset == "factor_panel":
        base = outputs / "factor-panel"
        if not base.is_dir():
            return None  # 源目录缺失 → 无法校验（保持可用，待导出层自行更新）
        files = []
        for p in base.rglob("*.jsonl.gz"):
            rel = p.relative_to(base)
            if len(rel.parts) != 4:
                continue
            if not __import__("re").fullmatch(r"\d{4}-\d{2}-\d{2}[.]jsonl[.]gz$", p.name):
                continue
            files.append(p)
        date_re = __import__("re").compile(r"(\d{4}-\d{2}-\d{2})[.]jsonl[.]gz$")
    elif dataset == "score_cache":
        base = outputs / "score-cache"
        if not base.is_dir():
            return None
        files = [p for p in sorted(base.glob("*.jsonl"))
                 if __import__("re").fullmatch(r".+_v\d+_.+_\d{4}-\d{2}-\d{2}[.]jsonl", p.name)]
        date_re = __import__("re").compile(r"_(\d{4}-\d{2}-\d{2})[.]jsonl$")
    elif dataset == "custom_factor_panel":
        base = factors_dir() / "values" / "panels"
        if not base.is_dir():
            return None
        files = []
        for key_dir in sorted(base.iterdir()):
            if not key_dir.is_dir() or not __import__("re").fullmatch(r"[0-9a-f]{64}", key_dir.name):
                continue
            for p in sorted(key_dir.glob("*.json")):
                if not __import__("re").fullmatch(r"\d{4}-\d{2}-\d{2}[.]json", p.name):
                    continue
                try:
                    date.fromisoformat(p.name[:-5])
                except ValueError:
                    continue
                files.append(p)
        date_re = __import__("re").compile(r"(\d{4}-\d{2}-\d{2})[.]json$")
    elif dataset == "minute_bars":
        base = data_root() / "store" / "minute"
        if not base.is_dir():
            return None
        files = []
        for pdir in sorted(base.iterdir()):
            if not pdir.is_dir() or pdir.name not in {"m1", "m5", "m15", "m30", "m60"}:
                continue
            for cdir in pdir.iterdir():
                if not cdir.is_dir():
                    continue
                for p in cdir.glob("*.jsonl.gz"):
                    if __import__("re").fullmatch(r"\d{4}-\d{2}-\d{2}[.]jsonl[.]gz$", p.name):
                        files.append(p)
        files.sort()
        date_re = __import__("re").compile(r"(\d{4}-\d{2}-\d{2})[.]jsonl[.]gz$")
    else:
        return None
    entries = []
    latest = None
    for p in sorted(files):
        st = p.stat()
        rel = p.relative_to(base).as_posix()
        entries.append(f"{rel}|{st.st_size}|{st.st_mtime_ns}")
        m = date_re.search(p.name)
        if m:
            d = m.group(1)
            if latest is None or d > latest:
                latest = d
    digest = hashlib.sha256("\n".join(entries).encode("utf-8")).hexdigest()
    return {"rows": str(len(files)), "watermark": latest, "extra": digest}


def _base_current_source_fingerprint(dataset: str):
    """与 analytics_export.py / Java 读取侧同 SQL：当前 market.db 的源表指纹。"""
    if dataset in _OUTPUT_DATASETS:
        return _current_output_source_fingerprint(dataset)
    db = market_db()
    if not db.is_file():
        return None
    try:
        con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
    except Exception:
        return None
    try:
        def exists(table):
            return con.execute(
                "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                (table,)).fetchone() is not None

        if dataset in ("kline_daily", "kline_weekly", "kline_monthly", "trading_calendar"):
            if exists("data_coverage"):
                row = con.execute(
                    "SELECT CAST(SUM(bars) AS TEXT), CAST(MAX(last_date) AS TEXT),"
                    " CAST(MAX(updated_at) AS TEXT) FROM data_coverage"
                    " WHERE period='DAILY'").fetchone()
                if row and row[0] not in (None, "0"):
                    return _fp_row(row)
            if not exists("kline_daily"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
                " FROM kline_daily").fetchone())
        if dataset == "kline_index":
            if not exists("kline_index"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
                " FROM kline_index").fetchone())
        if dataset == "factor_daily":
            if exists("factor_coverage"):
                row = con.execute(
                    "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(last_date) AS TEXT),"
                    " CAST(COALESCE(SUM(factor_version), 0) AS TEXT) FROM factor_coverage"
                ).fetchone()
                if row and row[0] not in (None, "0"):
                    return _fp_row(row)
            if not exists("factor_daily"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
                " FROM factor_daily").fetchone())
        if dataset == "fin_data_versions":
            if not exists("fin_data_versions"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT),"
                " CAST(MAX(COALESCE(observed_date, visible_date, report_date)) AS TEXT),"
                " CAST(MAX(visible_date) AS TEXT) FROM fin_data_versions").fetchone())
        if dataset == "corporate_events":
            if not exists("corporate_events"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(ex_date) AS TEXT),"
                " CAST(MAX(created_at) AS TEXT) FROM corporate_events").fetchone())
        if dataset == "stock_master":
            if not exists("stock_master"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(updated_at) AS TEXT), NULL"
                " FROM stock_master").fetchone())
        if dataset == "stock_enrichment":
            if not exists("stock_enrichment"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(updated_at) AS TEXT),"
                " CAST(MAX(enriched_at) AS TEXT) FROM stock_enrichment").fetchone())
        if dataset == "stock_industry_history":
            if not exists("stock_industry_history"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(effective_date) AS TEXT),"
                " CAST(MAX(created_at) AS TEXT) FROM stock_industry_history").fetchone())
        if dataset == "universe_history":
            if not exists("universe_history"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(trade_date) AS TEXT), NULL"
                " FROM universe_history").fetchone())
        if dataset == "macro_series":
            if not exists("macro_series"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(as_of) AS TEXT), NULL"
                " FROM macro_series").fetchone())
        if dataset == "research_reports":
            if not exists("research_reports"):
                return None
            return _fp_row(con.execute(
                "SELECT CAST(COUNT(*) AS TEXT), CAST(MAX(fetched_at) AS TEXT),"
                " CAST(MAX(publish_date) AS TEXT) FROM research_reports").fetchone())
        return None
    except Exception:
        return None
    finally:
        con.close()


def _source_revision(dataset: str):
    """源表 revision（与 exporter/Java 同 schema）；无 revision 表 → None。"""
    db = market_db()
    if not db.is_file():
        return None
    try:
        con = sqlite3.connect(db.resolve().as_uri() + "?mode=ro", uri=True)
        try:
            if con.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?",
                           (_REVISION_TABLE,)).fetchone() is None:
                return None
            key = _REVISION_ALIASES.get(dataset, dataset)
            row = con.execute(
                "SELECT revision FROM " + _REVISION_TABLE + " WHERE dataset=?", (key,)
            ).fetchone()
            return str(row[0]) if row is not None else "0"
        finally:
            con.close()
    except Exception:
        return None


def _current_source_fingerprint(dataset: str):
    """基础聚合指纹 + 源表 revision（触发器兜底 in-place 写入）。"""
    if dataset in _OUTPUT_DATASETS:
        return _current_output_source_fingerprint(dataset)
    fp = _base_current_source_fingerprint(dataset)
    if fp is None:
        return None
    rev = _source_revision(dataset)
    if rev is None:
        return fp
    out = dict(fp)
    out["extra"] = ((out.get("extra") or "") + "|rev=" + rev)
    return out


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def _safe_resolve(root: Path, rel: str) -> Path | None:
    try:
        base = root.resolve()
        p = (base / rel).resolve()
        return p if p == base or base in p.parents else None
    except Exception:
        return None


def _parquet_glob(dataset: str) -> str | None:
    """通过全局/数据集 manifest 校验后才返回 Parquet glob；失败缓存 None 并回退旧数据源。"""
    root = analytics_root()
    key = (str(root), dataset)
    if key in _validation_cache:
        return _validation_cache[key]

    def fail(reason: str) -> None:
        print(f"[analytics_read] 数据集 {dataset} 校验失败，回退旧数据源: {reason}",
              file=sys.stderr)
        _validation_cache[key] = None
        return None

    try:
        if not _has_manifest(root):
            return fail("manifest.json 不存在")
        gj = json.loads((root / "manifest.json").read_text(encoding="utf-8"))
        if not isinstance(gj, dict) or gj.get("format") != "free-harness-analytics":
            return fail("全局 manifest format 不匹配")
        if gj.get("layerVersion") != 1:
            return fail(f"layerVersion 不匹配: {gj.get('layerVersion')}")
        datasets = gj.get("datasets")
        if not isinstance(datasets, dict):
            return fail("全局 manifest 缺少 datasets")
        entry = datasets.get(dataset)
        if not isinstance(entry, dict):
            return fail("全局 manifest 未登记该数据集")
        if entry.get("status") != "complete":
            return fail(f"全局 manifest status={entry.get('status')}")
        rel = entry.get("manifest")
        if not isinstance(rel, str) or not rel:
            return fail("缺少 dataset manifest 路径")
        mp = _safe_resolve(root, rel)
        if mp is None or not mp.is_file():
            return fail(f"dataset manifest 不存在: {rel}")
        dm = json.loads(mp.read_text(encoding="utf-8"))
        if not isinstance(dm, dict) or dm.get("dataset") != dataset:
            return fail("dataset manifest dataset 名不匹配")
        if dm.get("status") != "complete":
            return fail(f"dataset status={dm.get('status')}")
        if dm.get("schemaVersion") != 1:
            return fail(f"schemaVersion={dm.get('schemaVersion')}")
        if dm.get("format") != "parquet":
            return fail(f"format={dm.get('format')}")
        parts = dm.get("partitions")
        if not isinstance(parts, list):
            return fail("缺少 partitions")
        if dm.get("partitionCount") != len(parts):
            return fail(f"partitionCount 不一致: {dm.get('partitionCount')} != {len(parts)}")
        fp_expected = dm.get("sourceFingerprint")
        if isinstance(fp_expected, dict):
            current = _current_source_fingerprint(dataset)
            if current is not None and current != fp_expected:
                return fail(f"源数据已过期: manifest={fp_expected} current={current}")
        sum_rows = 0
        for i, p in enumerate(parts):
            if not isinstance(p, dict):
                return fail(f"partition[{i}] 非法")
            path = p.get("path")
            rows = p.get("rows")
            size = p.get("bytes")
            sha = p.get("sha256")
            if (not isinstance(path, str) or not path or not isinstance(rows, int)
                    or rows < 0 or not isinstance(size, int) or size < 0
                    or not isinstance(sha, str) or not sha):
                return fail(f"partition[{i}] 字段缺失")
            fp = _safe_resolve(root, path)
            if fp is None or not fp.is_file():
                return fail(f"分区文件不存在/路径非法: {path}")
            if fp.stat().st_size != size:
                return fail(f"分区大小不匹配: {path}")
            if _sha256_file(fp).lower() != sha.lower():
                return fail(f"分区 sha256 不匹配: {path}")
            sum_rows += rows
        if dm.get("rowCount") != sum_rows:
            return fail(f"rowCount 不一致: {dm.get('rowCount')} != {sum_rows}")
        if entry.get("rowCount") is not None and entry.get("rowCount") != sum_rows:
            return fail("全局 manifest rowCount 不一致")
        if entry.get("partitionCount") is not None and entry.get("partitionCount") != len(parts):
            return fail("全局 manifest partitionCount 不一致")
        d = root / dataset
        if not d.is_dir():
            return fail("数据集目录不存在")
        try:
            has_direct = any(p.is_file() and p.suffix == ".parquet" for p in d.iterdir())
        except OSError:
            return fail("数据集目录不可读")
        base = d.as_posix()
        glob = (base + "/*.parquet") if has_direct else (base + "/**/*.parquet")
        if not has_direct and not any(d.glob("**/*.parquet")):
            return fail("目录无 Parquet 文件")
        _validation_cache[key] = glob
        return glob
    except Exception as e:
        return fail(str(e))


def dataset_available(dataset: str) -> bool:
    return _parquet_glob(dataset) is not None


def _connection():
    global _conn, _conn_root
    root = analytics_root()
    if _conn is not None and _conn_root == str(root):
        return _conn
    try:
        import duckdb
    except Exception:
        return None
    try:
        _conn = duckdb.connect()
        _conn.execute("SET threads = 4")
        _conn.execute("SET memory_limit = '2GB'")
        _conn_root = str(root)
        return _conn
    except Exception:
        _conn = None
        return None


def _query(sql: str, params=()):
    con = _connection()
    if con is None:
        return None
    return con.execute(sql, list(params)).fetchall()


def load_bars(start: date, end: date):
    """code -> (dates, opens, closes) QFQ；与 factor_ic_study.load_bars 同口径。"""
    k = _parquet_glob("kline_daily")
    f = _parquet_glob("factor_daily")
    if not k or not f:
        return None
    sql = (
        "SELECT k.code, k.trade_date, k.open, k.close, f.factor "
        f"FROM read_parquet('{k}', hive_partitioning=true) k "
        f"JOIN read_parquet('{f}', hive_partitioning=true) f "
        " ON f.market = k.market AND f.code = k.code AND f.trade_date = k.trade_date "
        "WHERE k.market = 'CN' AND k.trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
        " AND f.factor > 0 AND k.open IS NOT NULL AND k.close IS NOT NULL "
        "ORDER BY k.code, k.trade_date")
    try:
        rows = _query(sql, (start.isoformat(), end.isoformat()))
    except Exception as e:
        print(f"[analytics_read] load_bars failed, fallback sqlite: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    out = {}
    for code, d, op, cl, fac in rows:
        rec = out.setdefault(code, ([], [], []))
        rec[0].append(d.isoformat() if hasattr(d, "isoformat") else str(d)[:10])
        rec[1].append(float(op) * float(fac))
        rec[2].append(float(cl) * float(fac))
    return out


def load_index(code: str, start: date, end: date, *, lookback: int = 0):
    g = _parquet_glob("kline_index")
    if not g:
        return None
    sql = (
        "WITH history AS ("
        f"  SELECT trade_date, open, close FROM read_parquet('{g}', hive_partitioning=true)"
        "   WHERE code = ? AND trade_date < CAST(? AS DATE) ORDER BY trade_date DESC LIMIT ?"
        ") SELECT trade_date, open, close FROM history "
        "UNION ALL "
        f"SELECT trade_date, open, close FROM read_parquet('{g}', hive_partitioning=true)"
        " WHERE code = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
        "ORDER BY trade_date")
    try:
        rows = _query(sql, (code, start.isoformat(), lookback, code,
                            start.isoformat(), end.isoformat()))
    except Exception as e:
        print(f"[analytics_read] load_index failed, fallback sqlite: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    if not rows:
        return None
    dates = [r[0].isoformat() if hasattr(r[0], "isoformat") else str(r[0])[:10] for r in rows]
    if dates[-1] < start.isoformat():
        return None
    return dates, [r[1] for r in rows], [r[2] for r in rows]


def index_closes(code: str, day: date, limit: int = 60):
    g = _parquet_glob("kline_index")
    if not g:
        return None
    sql = (
        f"SELECT trade_date, close FROM read_parquet('{g}', hive_partitioning=true)"
        " WHERE code = ? AND trade_date <= CAST(? AS DATE) "
        "ORDER BY trade_date DESC LIMIT ?")
    try:
        rows = _query(sql, (code, day.isoformat(), limit))
    except Exception as e:
        print(f"[analytics_read] index_closes failed, fallback sqlite: {e}", file=sys.stderr)
        return None
    return rows


def daily_rows(start: date, end: date):
    """原始日线（NONE 口径）行，供 validate_distribution_proxy 等日线形态研究使用。
    返回 [(code, 'YYYY-MM-DD', open, high, low, close, volume), ...]；分析层不可用返回 None。
    """
    g = _parquet_glob("kline_daily")
    if not g:
        return None
    sql = (
        f"SELECT code, CAST(trade_date AS DATE), open, high, low, close, volume"
        f" FROM read_parquet('{g}', hive_partitioning=true)"
        " WHERE market = 'CN' AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE)"
        " AND year BETWEEN ? AND ?"
        " ORDER BY code, trade_date")
    try:
        rows = _query(sql, (start.isoformat(), end.isoformat(), start.year, end.year))
    except Exception as e:
        print(f"[analytics_read] daily_rows failed, fallback sqlite: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    out = []
    for code, d, op, hi, lo, cl, vol in rows:
        ds = d.isoformat() if hasattr(d, "isoformat") else str(d)[:10]
        out.append((code, ds, op, hi, lo, cl, vol))
    return out


def current_industry_map():
    g = _parquet_glob("stock_enrichment")
    if not g:
        return None
    sql = (
        f"SELECT code, industry FROM read_parquet('{g}', hive_partitioning=true)"
        " WHERE market = 'CN'")
    try:
        rows = _query(sql)
    except Exception as e:
        print(f"[analytics_read] current_industry_map failed, fallback: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    return {code: industry for code, industry in rows if code and industry}


def industry_history():
    g = _parquet_glob("stock_industry_history")
    if not g:
        return None
    sql = (
        f"SELECT code, industry, effective_date FROM read_parquet('{g}', hive_partitioning=true)"
        " WHERE market = 'CN' AND industry IS NOT NULL AND industry <> ''")
    try:
        rows = _query(sql)
    except Exception as e:
        print(f"[analytics_read] industry_history failed, fallback: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    out = defaultdict(set)
    for code, industry, d in rows:
        try:
            ds = d.isoformat() if hasattr(d, "isoformat") else str(d)[:10]
            out[code].add((date.fromisoformat(ds), industry))
        except Exception:
            continue
    return {code: sorted(vals) for code, vals in out.items()}


# ══════════════════════════════════════════════════════════════════
# 因子面板 Parquet（outputs/factor-panel/**/*.jsonl.gz → factor_panel 数据集）
# ══════════════════════════════════════════════════════════════════

def factor_panel_available() -> bool:
    return _parquet_glob("factor_panel") is not None


def _panel_key() -> dict | None:
    global _selected_panel_key
    if _selected_panel_key is not None:
        return _selected_panel_key
    root = analytics_root()
    keys = []
    man = root / "_manifest" / "factor_panel.json"
    if man.is_file():
        try:
            data = json.loads(man.read_text(encoding="utf-8"))
            for p in data.get("partitions", []):
                k = p.get("key") or {}
                if all(x in k for x in ("panel_version", "lag", "revision")):
                    keys.append((str(k["panel_version"]), str(k["lag"]), str(k["revision"])))
        except Exception:
            pass
    keys = sorted(set(keys))
    if not keys:
        # manifest 缺分区信息时退回查询 distinct（仅取一组）
        g = _parquet_glob("factor_panel")
        if not g:
            return None
        try:
            rows = _query(
                f"SELECT DISTINCT panel_version, lag, revision FROM "
                f"read_parquet('{g}', hive_partitioning=true) ORDER BY 1,2,3")
            keys = [(str(a), str(b), str(c)) for a, b, c in (rows or [])]
        except Exception:
            keys = []
    if not keys:
        return None
    revision = ""
    try:
        revision = (runtime_dir() / "factor-panel.revision").read_text(encoding="utf-8").strip()
    except OSError:
        pass
    preferred = None
    if revision:
        pref = [k for k in keys if k[2] == revision]
        if pref:
            preferred = sorted(pref)[-1]
    chosen = preferred or keys[-1]
    _selected_panel_key = {"panel_version": chosen[0], "lag": chosen[1], "revision": chosen[2]}
    return _selected_panel_key


def panel_dates(start: date, end: date) -> list[date]:
    g = _parquet_glob("factor_panel")
    key = _panel_key()
    if not g or not key:
        return []
    sql = (
        f"SELECT DISTINCT CAST(trade_date AS DATE) FROM read_parquet('{g}', "
        "hive_partitioning=true) "
        "WHERE panel_version = ? AND lag = ? AND revision = ? "
        "AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) ORDER BY 1")
    try:
        rows = _query(sql, (key["panel_version"], key["lag"], key["revision"],
                            start.isoformat(), end.isoformat())) or []
    except Exception as e:
        print(f"[analytics_read] panel_dates failed, fallback gz: {e}", file=sys.stderr)
        return []
    out = []
    for (d,) in rows:
        out.append(d if isinstance(d, date) else date.fromisoformat(str(d)[:10]))
    return out


def panel_rows(day: date):
    g = _parquet_glob("factor_panel")
    key = _panel_key()
    if not g or not key:
        return None
    sql = (
        f"SELECT code, factors, lq, st, bse FROM read_parquet('{g}', hive_partitioning=true) "
        "WHERE panel_version = ? AND lag = ? AND revision = ? "
        "AND trade_date = CAST(? AS DATE)")
    try:
        rows = _query(sql, (key["panel_version"], key["lag"], key["revision"],
                            day.isoformat()))
    except Exception as e:
        print(f"[analytics_read] panel_rows failed, fallback gz: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    out = []
    for code, factors, lq, st, bse in rows:
        out.append({"c": code, "f": factors or {}, "lq": bool(lq) if lq is not None else True,
                    "st": bool(st) if st is not None else False,
                    "bse": bool(bse) if bse is not None else False})
    return out


def panel_asset_scale(day: date):
    g = _parquet_glob("factor_panel")
    key = _panel_key()
    if not g or not key:
        return None
    sql = (
        f"SELECT code, factors.ASSET_SCALE FROM read_parquet('{g}', hive_partitioning=true) "
        "WHERE panel_version = ? AND lag = ? AND revision = ? "
        "AND trade_date = CAST(? AS DATE) AND factors.ASSET_SCALE IS NOT NULL")
    try:
        rows = _query(sql, (key["panel_version"], key["lag"], key["revision"],
                            day.isoformat()))
    except Exception as e:
        print(f"[analytics_read] panel_asset_scale failed, fallback gz: {e}", file=sys.stderr)
        return None
    if rows is None:
        return None
    return {code: float(v) for code, v in rows}
