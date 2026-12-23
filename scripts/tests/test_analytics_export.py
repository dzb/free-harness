"""DuckDB 分析层导出回归：Parquet 分区 + manifest + 原子替换。"""
import gzip
import hashlib
import json
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))


class AnalyticsExportTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.root = Path(self._tmp.name)
        self.app = self.root / "app"
        self.app.mkdir()
        db = self.app / "market.db"
        con = sqlite3.connect(db)
        con.executescript("""
            CREATE TABLE kline_daily(market CHAR(2), code CHAR(6), trade_date DATE,
                open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),
                close DECIMAL(12,4), volume BIGINT, amount DECIMAL(20,4), adjust VARCHAR(4));
            CREATE TABLE kline_index(code CHAR(12), trade_date DATE,
                open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),
                close DECIMAL(12,4), volume BIGINT);
            CREATE TABLE factor_daily(market CHAR(2), code CHAR(6),
                trade_date DATE, factor DECIMAL(12,8));
            CREATE TABLE fin_data_versions(code VARCHAR(6), report_date DATE,
                visible_date DATE, revision_id VARCHAR(64), observed_date DATE, publish_date DATE,
                revenue DECIMAL(20,4), net_profit DECIMAL(20,4), roe DECIMAL(10,4),
                eps DECIMAL(12,4), bps DECIMAL(12,4), gross_margin DECIMAL(10,4),
                net_margin DECIMAL(10,4), debt_ratio DECIMAL(10,4), current_ratio DECIMAL(10,4),
                revenue_yoy DECIMAL(10,4), profit_yoy DECIMAL(10,4), op_cf_ps DECIMAL(12,4),
                total_assets DECIMAL(20,4), total_equity DECIMAL(20,4), fetched_at TIMESTAMP,
                PRIMARY KEY(code, report_date, visible_date, revision_id));
            CREATE TABLE corporate_events(market CHAR(2), code CHAR(6), ex_date DATE,
                dividend_per_share DECIMAL(12,4), per_share_bonus DECIMAL(12,4),
                allotment_ratio DECIMAL(12,4), allotment_price DECIMAL(12,4),
                source VARCHAR(32), created_at TIMESTAMP,
                PRIMARY KEY(market, code, ex_date));
            CREATE TABLE stock_master(market CHAR(2), code CHAR(6), name TEXT,
                exchange VARCHAR(8), board VARCHAR(8), area TEXT, updated_at TIMESTAMP,
                PRIMARY KEY(market, code));
            CREATE TABLE stock_enrichment(market CHAR(2), code CHAR(6), industry TEXT,
                concept_tags TEXT, enriched_at TEXT, updated_at TIMESTAMP,
                PRIMARY KEY(market, code));
            CREATE TABLE stock_industry_history(market CHAR(2), code CHAR(6),
                industry VARCHAR(64), concept_tags TEXT, effective_date DATE,
                source VARCHAR(32), created_at TIMESTAMP,
                PRIMARY KEY(market, code, effective_date));
            CREATE TABLE universe_history(trade_date TEXT, code TEXT, name TEXT,
                is_st INTEGER, PRIMARY KEY(trade_date, code));
        """)
        con.executemany("INSERT INTO kline_daily VALUES (?,?,?,?,?,?,?,?,?,?)", [
            ("CN", "600519", "2023-12-29", 10, 11, 9.5, 10.5, 1000, 10000, "NONE"),
            ("CN", "600519", "2024-01-02", 10.5, 12, 10, 11.5, 2000, 20000, "NONE"),
            ("CN", "600519", "2024-01-03", 11.5, 13, 11, 12.5, 1000, 12000, "NONE"),
            ("CN", "000001", "2024-06-03", 5, 5.5, 4.8, 5.2, 3000, 15000, "NONE"),
        ])
        con.executemany("INSERT INTO kline_index VALUES (?,?,?,?,?,?,?)", [
            ("SH000300", "2024-01-02", 100, 101, 99, 100.5, 100000),
        ])
        con.executemany("INSERT INTO factor_daily VALUES (?,?,?,?)", [
            ("CN", "600519", "2024-01-02", 1.0),
            ("CN", "600519", "2023-12-29", 0.9),
        ])
        con.execute("INSERT INTO fin_data_versions VALUES "
                    "('600519','2024-03-31','2024-04-20','rev1','2024-04-20','2024-04-20',"
                    "100,10,5,1,20,30,20,50,1.5,10,8,2,500,300,'2024-04-20 10:00:00')")
        con.execute("INSERT INTO corporate_events VALUES "
                    "('CN','600519','2024-06-20',1.0,0.1,0,0,'test','2024-06-01T00:00:00Z')")
        con.execute("INSERT INTO stock_master VALUES "
                    "('CN','600519','贵州茅台','SSE','MAIN','贵州','2024-01-01T00:00:00Z')")
        con.execute("INSERT INTO stock_enrichment VALUES "
                    "('CN','600519','白酒','[\"白酒\"]','2024-01-01T00:00:00Z','2024-01-01T00:00:00Z')")
        con.execute("INSERT INTO stock_industry_history VALUES "
                    "('CN','600519','白酒','[\"白酒\"]','2024-01-01','stock_info','2024-01-01T00:00:00Z')")
        con.executemany("INSERT INTO universe_history VALUES (?,?,?,?)", [
            ("2024-01-02", "600519", "贵州茅台", 0),
        ])
        con.commit()
        con.close()

        # 因子面板（按日 gzip JSONL）与评分缓存（按日 JSONL）
        panel = self.root / "outputs" / "factor-panel" / "v9" / "lag90" / "r2"
        panel.mkdir(parents=True)
        for day, roe in (("2024-01-02", 12.5), ("2024-01-03", 13.5)):
            with gzip.open(panel / f"{day}.jsonl.gz", "wt", encoding="utf-8") as f:
                f.write(json.dumps({"c": "600519", "f": {"ROE": roe, "PB": 3.0},
                                    "lq": True, "st": False, "bse": False, "vg": False,
                                    "mg": False, "m20v": False, "m20": 1.2}) + "\n")
                f.write(json.dumps({"c": "000001", "f": {"ROE": 8.0, "PB": 0.8},
                                    "lq": True, "st": False, "bse": False, "vg": False,
                                    "mg": False, "m20v": False, "m20": 0.9}) + "\n")
        sc = self.root / "outputs" / "score-cache"
        sc.mkdir(parents=True)
        (sc / "aigu2_v12_62649b7a8276c0a8_2024-01-02.jsonl").write_text(
            json.dumps({"code": "600519", "name": "贵州茅台", "industry": "白酒",
                        "techScore": 80, "aiguScore": 75.5}) + "\n"
            + json.dumps({"code": "000001", "name": "平安银行", "industry": "银行",
                          "techScore": 60, "aiguScore": 55.0}) + "\n", encoding="utf-8")
        (sc / "aigu_v19_62649b7a8276c0a8_cal1_r2_uabc_taxdef_lag90_2024-01-03.jsonl"
         ).write_text(json.dumps({"code": "600519", "name": "贵州茅台", "industry": "白酒",
                                  "techScore": 82, "aiguScore": 78.0}) + "\n",
                         encoding="utf-8")

    def run_export(self, *args):
        args = (*args, "--outputs", str(self.root / "outputs"))
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app)}
        return subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"), *args],
            env=env, capture_output=True, text=True)

    def test_export_partitions_manifest_and_atomic_rerun(self):
        import duckdb
        out = self.root / "analytics_v1"
        proc = self.run_export("--out", str(out))
        self.assertEqual(proc.returncode, 0, proc.stderr)

        manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual("free-harness-analytics", manifest["format"])
        self.assertEqual(1, manifest["layerVersion"])
        self.assertEqual(4, manifest["datasets"]["kline_daily"]["rowCount"])
        self.assertEqual("2024-06-03", manifest["datasets"]["kline_daily"]["watermark"])
        self.assertEqual("2024-06-03", manifest["source"]["signals"]["klineLatest"])
        self.assertEqual(2, manifest["datasets"]["kline_daily"]["partitionCount"])
        self.assertEqual(2, manifest["datasets"]["factor_daily"]["partitionCount"])

        self.assertTrue((out / "kline_daily" / "year=2023" / "part-00000.parquet").is_file())
        self.assertTrue((out / "kline_daily" / "year=2024" / "part-00000.parquet").is_file())
        self.assertTrue((out / "stock_master" / "part-00000.parquet").is_file())
        self.assertFalse(list(out.glob(".tmp-*")), "不应残留临时目录")

        ds = json.loads((out / "_manifest" / "kline_daily.json").read_text(encoding="utf-8"))
        self.assertEqual("complete", ds["status"])
        self.assertEqual("ZSTD", ds["compression"])
        self.assertEqual(4, sum(p["rows"] for p in ds["partitions"]))
        self.assertEqual(2, len(ds["partitions"]))
        for p in ds["partitions"]:
            fp = out / p["path"]
            self.assertTrue(fp.is_file())
            self.assertEqual(p["bytes"], fp.stat().st_size)
            self.assertEqual(hashlib.sha256(fp.read_bytes()).hexdigest(), p["sha256"])

        con = duckdb.connect()
        try:
            rows = con.execute(
                "SELECT year, COUNT(*), ROUND(SUM(close), 1) "
                "FROM read_parquet(?, hive_partitioning=true) GROUP BY year ORDER BY year",
                [str((out / "kline_daily" / "year=*" / "*.parquet").as_posix())]).fetchall()
            self.assertEqual([(2023, 1, 10.5), (2024, 3, 29.2)], [(int(a), int(b), round(float(c),1)) for a,b,c in rows])
            total = con.execute(
                "SELECT COUNT(*) FROM read_parquet(?)",
                [str((out / "trading_calendar" / "part-00000.parquet").as_posix())]).fetchone()[0]
            self.assertEqual(4, total)
        finally:
            con.close()

        # 夹具中的代码只有 4 根日线（<20 根）→ 周/月线按 Java 口径跳过（专用用例覆盖 >=20 根）
        for ds_name in ("kline_weekly", "kline_monthly"):
            self.assertEqual(0, manifest["datasets"][ds_name]["rowCount"], ds_name)
            self.assertEqual(0, manifest["datasets"][ds_name]["partitionCount"], ds_name)
        con = duckdb.connect()
        try:
            # 因子面板：面板版本/lag/修订/年份分区，因子保持嵌套 STRUCT
            self.assertEqual(1, manifest["datasets"]["factor_panel"]["partitionCount"])
            pman = json.loads((out / "_manifest" / "factor_panel.json").read_text(encoding="utf-8"))
            self.assertEqual(["panel_version", "lag", "revision", "year"], pman["partitionBy"])
            self.assertEqual(4, pman["rowCount"])
            panel_rows = con.execute(
                "SELECT code, trade_date, factors.ROE FROM read_parquet(?, hive_partitioning=true) "
                "WHERE code = '600519' ORDER BY trade_date",
                [str((out / "factor_panel" / "panel_version=v9" / "lag=lag90"
                      / "revision=r2" / "year=2024" / "*.parquet").as_posix())]).fetchall()
            self.assertEqual([(12.5,), (13.5,)], [(r[2],) for r in panel_rows])

            # 评分缓存：策略/版本/画像指纹/变体/年份分区
            self.assertEqual(2, manifest["datasets"]["score_cache"]["partitionCount"])
            self.assertEqual(3, manifest["datasets"]["score_cache"]["rowCount"])
            sman = json.loads((out / "_manifest" / "score_cache.json").read_text(encoding="utf-8"))
            self.assertEqual(["strategy_id", "cache_version", "profile_fp",
                              "cache_variant", "year"], sman["partitionBy"])
            variants = {p["key"]["strategy_id"]: p["key"]["cache_variant"]
                        for p in sman["partitions"]}
            self.assertEqual("base", variants["aigu2"])
            self.assertEqual("cal1_r2_uabc_taxdef_lag90", variants["aigu"])
            score_row = con.execute(
                "SELECT strategy_id, cache_version, aiguScore FROM read_parquet(?, "
                "hive_partitioning=true) WHERE code = '600519' ORDER BY strategy_id",
                [str((out / "score_cache" / "**" / "*.parquet").as_posix())]).fetchall()
            self.assertEqual([("aigu", "v19", 78.0), ("aigu2", "v12", 75.5)],
                             [tuple(r) for r in score_row])
        finally:
            con.close()

        # 删掉 2024 年行情后重导：旧年分区清理，其他数据集 manifest 条目保留
        sqlite = sqlite3.connect(self.app / "market.db")
        sqlite.execute("DELETE FROM kline_daily WHERE trade_date LIKE '2024%'")
        sqlite.commit()
        sqlite.close()
        proc2 = self.run_export("--out", str(out), "--datasets", "kline_daily")
        self.assertEqual(proc2.returncode, 0, proc2.stderr)
        self.assertFalse((out / "kline_daily" / "year=2024").exists(), "重导应清理陈旧分区")
        manifest2 = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(1, manifest2["datasets"]["kline_daily"]["rowCount"])
        self.assertIn("factor_daily", manifest2["datasets"], "未重导的数据集条目应保留")
        self.assertEqual(4, manifest2["datasets"]["trading_calendar"]["rowCount"])
        self.assertEqual("2023-12-29",
                         json.loads((out / "_manifest" / "kline_daily.json").read_text())["watermark"])


    def test_period_materialization_matches_java_rule_and_requires_20_bars(self):
        import duckdb
        from datetime import date, timedelta
        db = self.root / "period_rule.db"
        con = sqlite3.connect(db)
        con.execute("CREATE TABLE kline_daily(market CHAR(2), code CHAR(6), trade_date DATE,"
                    " open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),"
                    " close DECIMAL(12,4), volume BIGINT, amount DECIMAL(20,4),"
                    " adjust VARCHAR(4))")
        # 25 个工作日（5 个 ISO 周，跨 2024-01/02）+ 一只只有 5 根日线的短历史股票
        d, days = date(2024, 1, 2), []
        while len(days) < 25:
            if d.weekday() < 5:
                days.append(d)
            d += timedelta(days=1)
        for i, day in enumerate(days):
            px = 10 + i * 0.1
            con.execute("INSERT INTO kline_daily VALUES (?,?,?,?,?,?,?,?,?,?)",
                        ("CN", "600001", day.isoformat(), px, px + 0.2, px - 0.2,
                         px + 0.05, 100 + i, 1000 + i, "NONE"))
        for i, day in enumerate(days[:5]):
            con.execute("INSERT INTO kline_daily VALUES (?,?,?,?,?,?,?,?,?,?)",
                        ("CN", "600002", day.isoformat(), 5, 5.2, 4.8, 5.1, 50, 500, "NONE"))
        con.commit()
        con.close()

        out = self.root / "period_out"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"), "--db", str(db),
             "--out", str(out), "--datasets", "kline_weekly,kline_monthly"],
            env=env, capture_output=True, text=True)
        self.assertEqual(0, proc.returncode, proc.stderr)
        q = duckdb.connect()
        try:
            weekly = q.execute(
                "SELECT code, trade_date, period_start, open, high, low, close,"
                " volume, amount, bars FROM read_parquet(?, hive_partitioning=true) "
                "ORDER BY code, trade_date",
                [str((out / "kline_weekly" / "year=*" / "*.parquet").as_posix())]).fetchall()
            monthly = q.execute(
                "SELECT code, trade_date, period_start, open, high, low, close,"
                " volume, amount, bars FROM read_parquet(?, hive_partitioning=true) "
                "ORDER BY code, trade_date",
                [str((out / "kline_monthly" / "year=*" / "*.parquet").as_posix())]).fetchall()
        finally:
            q.close()
        self.assertTrue(weekly and all(r[0] == "600001" for r in weekly),
                        "不足 20 根日线的股票不应派生周线")
        self.assertTrue(monthly and all(r[0] == "600001" for r in monthly),
                        "不足 20 根日线的股票不应派生月线")
        # 逐周对齐 Java TechnicalSummary 聚合口径：周一起点、末日 trade_date、首开/末收/极值/求和
        by_week = {}
        for i, day in enumerate(days):
            monday = (day - timedelta(days=day.weekday())).isoformat()
            px = 10 + i * 0.1
            rec = by_week.setdefault(monday, {"days": [], "items": []})
            rec["days"].append(day.isoformat())
            rec["items"].append((px, px + 0.2, px - 0.2, px + 0.05, 100 + i, 1000 + i))
        self.assertEqual(len(by_week), len(weekly))
        for row, (monday, rec) in zip(weekly, sorted(by_week.items())):
            items = rec["items"]
            self.assertEqual(row[1].isoformat(), rec["days"][-1])
            self.assertEqual(row[2].isoformat(), monday)
            self.assertAlmostEqual(float(row[3]), items[0][0], places=4)
            self.assertAlmostEqual(float(row[4]), max(x[1] for x in items), places=4)
            self.assertAlmostEqual(float(row[5]), min(x[2] for x in items), places=4)
            self.assertAlmostEqual(float(row[6]), items[-1][3], places=4)
            self.assertEqual(int(row[7]), sum(x[4] for x in items))
            self.assertAlmostEqual(float(row[8]), sum(x[5] for x in items), places=1)
            self.assertEqual(int(row[9]), len(items))
        # 月线同理
        by_month = {}
        for i, day in enumerate(days):
            key = day.strftime("%Y-%m")
            rec = by_month.setdefault(key, {"days": [], "items": []})
            px = 10 + i * 0.1
            rec["days"].append(day.isoformat())
            rec["items"].append((px, px + 0.2, px - 0.2, px + 0.05, 100 + i, 1000 + i))
        self.assertEqual(len(by_month), len(monthly))
        for row, (month, rec) in zip(monthly, sorted(by_month.items())):
            items = rec["items"]
            self.assertEqual(row[1].isoformat(), rec["days"][-1])
            self.assertEqual(row[2].isoformat(), month + "-01")
            self.assertAlmostEqual(float(row[3]), items[0][0], places=4)
            self.assertAlmostEqual(float(row[4]), max(x[1] for x in items), places=4)
            self.assertAlmostEqual(float(row[5]), min(x[2] for x in items), places=4)
            self.assertAlmostEqual(float(row[6]), items[-1][3], places=4)
            self.assertEqual(int(row[7]), sum(x[4] for x in items))
            self.assertAlmostEqual(float(row[8]), sum(x[5] for x in items), places=1)
            self.assertEqual(int(row[9]), len(items))


    def test_non_raw_kline_adjust_blocks_export_and_preserves_manifest(self):
        out = self.root / "analytics_v1"
        proc = self.run_export("--out", str(out), "--datasets", "kline_daily")
        self.assertEqual(proc.returncode, 0, proc.stderr)
        manifest_before = (out / "manifest.json").read_bytes()
        part = out / "kline_daily" / "year=2024" / "part-00000.parquet"
        part_before = part.read_bytes()

        # 模拟存量双轨：写入一条 QFQ 行
        con = sqlite3.connect(self.app / "market.db")
        con.execute("UPDATE kline_daily SET adjust='QFQ' "
                    "WHERE code='600519' AND trade_date='2024-01-02'")
        con.commit()
        con.close()

        proc = self.run_export("--out", str(out), "--datasets", "kline_daily")
        self.assertNotEqual(proc.returncode, 0)
        self.assertIn("非 NONE adjust", proc.stderr)
        self.assertIn("QFQ", proc.stderr)
        self.assertEqual(manifest_before, (out / "manifest.json").read_bytes(),
                         "拒绝导出时不得改写旧 manifest")
        self.assertEqual(part_before, part.read_bytes(),
                         "拒绝导出时不得改动旧 Parquet")

        # 不依赖 kline_daily 的子集导出仍可正常执行
        proc = self.run_export("--out", str(out), "--datasets", "factor_daily")
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_incremental_export_skips_unchanged_reuses_partitions_and_refreshes_outputs(self):
        import time
        # 额外面板版本 v10，便于验证未变化面板分区复用
        panel10 = self.root / "outputs" / "factor-panel" / "v10" / "lag90" / "r2"
        panel10.mkdir(parents=True)
        with gzip.open(panel10 / "2024-01-02.jsonl.gz", "wt", encoding="utf-8") as f:
            f.write(json.dumps({"c": "600519", "f": {"ROE": 9.9, "PB": 1.0},
                                "lq": True, "st": False, "bse": False, "vg": False,
                                "mg": False, "m20v": False, "m20": 0.8}) + "\n")
        out = self.root / "analytics_inc"
        args = ("--out", str(out), "--datasets", "kline_daily,factor_daily,factor_panel")
        p1 = self.run_export(*args)
        self.assertEqual(p1.returncode, 0, p1.stderr)
        m1 = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        k23 = out / "kline_daily" / "year=2023" / "part-00000.parquet"
        k24 = out / "kline_daily" / "year=2024" / "part-00000.parquet"
        p10 = (out / "factor_panel" / "panel_version=v10" / "lag=lag90" / "revision=r2"
               / "year=2024" / "part-00000.parquet")
        p9 = (out / "factor_panel" / "panel_version=v9" / "lag=lag90" / "revision=r2"
              / "year=2024" / "part-00000.parquet")
        mtime_k23 = k23.stat().st_mtime_ns
        mtime_p10 = p10.stat().st_mtime_ns
        m1_ds = {d: m1["datasets"][d]["generatedAt"] for d in
                 ("kline_daily", "factor_daily", "factor_panel")}
        m1_panel = json.loads((out / "_manifest" / "factor_panel.json").read_text(encoding="utf-8"))
        m1_panel_fp = m1_panel["sourceFingerprint"]

        # 无源变化：全部数据集按 sourceFingerprint 跳过
        p2 = self.run_export(*args)
        self.assertEqual(p2.returncode, 0, p2.stderr)
        self.assertIn("skip kline_daily: unchanged", p2.stdout)
        self.assertIn("skip factor_daily: unchanged", p2.stdout)
        self.assertIn("skip factor_panel: unchanged", p2.stdout)
        m2 = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        for d in m1_ds:
            self.assertEqual(m1_ds[d], m2["datasets"][d]["generatedAt"], d)

        # 追加 2024 年 K 线：只重写 2024 分区，2023 分区复用（mtime 不变，manifest sha 不变）
        sqlite = sqlite3.connect(self.app / "market.db")
        sqlite.execute("INSERT INTO kline_daily VALUES "
                       "('CN','600519','2024-07-01',12.5,13,12,12.8,1500,18000,'NONE')")
        sqlite.commit()
        sqlite.close()
        p3 = self.run_export("--out", str(out), "--datasets", "kline_daily")
        self.assertEqual(p3.returncode, 0, p3.stderr)
        self.assertNotIn("skip kline_daily", p3.stdout)
        d3 = json.loads((out / "_manifest" / "kline_daily.json").read_text(encoding="utf-8"))
        self.assertEqual(5, d3["rowCount"])
        by_year = {p["key"]["year"]: p for p in d3["partitions"]}
        self.assertEqual(1, by_year[2023]["rows"])
        self.assertEqual(4, by_year[2024]["rows"])
        self.assertEqual(mtime_k23, k23.stat().st_mtime_ns, "未变化年份分区应复用")
        self.assertTrue(by_year[2023]["sourceFingerprint"])
        self.assertTrue(by_year[2024]["sourceFingerprint"])

        # 面板新增 2024-01-04（v9 组合变化）：v9 分区重写，v10 分区复用
        with gzip.open(self.root / "outputs" / "factor-panel" / "v9" / "lag90" / "r2"
                       / "2024-01-04.jsonl.gz", "wt", encoding="utf-8") as f:
            f.write(json.dumps({"c": "600519", "f": {"ROE": 14.5, "PB": 3.0},
                                "lq": True, "st": False, "bse": False, "vg": False,
                                "mg": False, "m20v": False, "m20": 1.2}) + "\n")
        p4 = self.run_export("--out", str(out), "--datasets", "factor_panel")
        self.assertEqual(p4.returncode, 0, p4.stderr)
        fp_manifest = json.loads((out / "_manifest" / "factor_panel.json").read_text(encoding="utf-8"))
        self.assertEqual(6, fp_manifest["rowCount"])
        fp_by_key = {tuple(sorted(p["key"].items())): p for p in fp_manifest["partitions"]}
        self.assertEqual(2, len(fp_by_key))
        self.assertEqual(mtime_p10, p10.stat().st_mtime_ns, "未变化面板分区应复用")
        self.assertNotEqual(m1_panel_fp, fp_manifest["sourceFingerprint"],
            "新增面板日后输出清单指纹应变化并重写 manifest")

        # 分区文件缺失时自动回退重导；--full 强制全量重写
        k23.unlink()
        p5 = self.run_export("--out", str(out), "--datasets", "kline_daily")
        self.assertEqual(p5.returncode, 0, p5.stderr)
        self.assertTrue(k23.is_file(), "缺失分区应被自动重建")
        time.sleep(1.05)
        before_full = k23.stat().st_mtime_ns
        p6 = self.run_export("--out", str(out), "--datasets", "kline_daily", "--full")
        self.assertEqual(p6.returncode, 0, p6.stderr)
        self.assertNotIn("unchanged", p6.stdout)
        self.assertNotEqual(before_full, k23.stat().st_mtime_ns, "--full 应重写分区")

    def test_same_day_universe_overwrite_detected_by_source_revision(self):
        """UPDATE 同一行（行数/最大日期不变）也要被 revision 看见并重导出。"""
        out = self.root / "analytics_revision"
        args = ("--out", str(out), "--datasets", "universe_history")
        p1 = self.run_export(*args)
        self.assertEqual(p1.returncode, 0, p1.stderr)
        dm_path = out / "_manifest" / "universe_history.json"
        m1 = json.loads(dm_path.read_text(encoding="utf-8"))
        fp1 = m1["sourceFingerprint"]
        self.assertTrue(fp1["extra"].endswith("|rev=0"), fp1)

        con = sqlite3.connect(self.app / "market.db")
        con.execute("UPDATE universe_history SET name=? WHERE trade_date=? AND code=?",
                    ("贵州茅台酒股份有限公司", "2024-01-02", "600519"))
        con.commit()
        con.close()

        p2 = self.run_export(*args)
        self.assertEqual(p2.returncode, 0, p2.stderr)
        self.assertNotIn("skip universe_history", p2.stdout,
                         "同日覆盖必须发现（旧指纹 rows/watermark 完全相同）")
        m2 = json.loads(dm_path.read_text(encoding="utf-8"))
        fp2 = m2["sourceFingerprint"]
        self.assertEqual(fp1["rows"], fp2["rows"])
        self.assertEqual(fp1["watermark"], fp2["watermark"])
        self.assertNotEqual(fp1["extra"], fp2["extra"])
        self.assertTrue(fp2["extra"].endswith("|rev=1"), fp2)

        import duckdb
        parquet = next((out / "universe_history").rglob("*.parquet")).as_posix()
        names = [r[0] for r in duckdb.connect().execute(
            f"SELECT name FROM read_parquet('{parquet}')").fetchall()]
        self.assertIn("贵州茅台酒股份有限公司", names)

    def test_output_datasets_freshness_and_exported_nested_columns(self):
        import analytics_read
        import duckdb
        sc_file = self.root / "outputs" / "score-cache" / (
            "aigu2_v12_62649b7a8276c0a8_2024-01-02.jsonl")
        lines = sc_file.read_text(encoding="utf-8").splitlines()
        first = json.loads(lines[0])
        first.update({
            "entryTimingScore": 77,
            "valuationFactors": {"PE": 12.5, "PB": 2.5},
            "scoreCoverage": {"aigu2": 0.9},
            "missingFactors": {"aigu2": ["ROE"]},
            "factorContributions": {"aigu2": {"ROE": 0.2}},
        })
        lines[0] = json.dumps(first)
        sc_file.write_text("\n".join(lines) + "\n", encoding="utf-8")

        out = self.root / "analytics_out"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app),
               "HARNESS_HOME": str(self.root),
               "HARNESS_ANALYTICS_DIR": str(out)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--outputs", str(self.root / "outputs"),
             "--datasets", "factor_panel,score_cache"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)

        con = duckdb.connect()
        try:
            row = con.execute(
                "SELECT entryTimingScore, valuationFactorsJson, scoreCoverageJson,"
                " missingFactorsJson, factorContributionsJson FROM read_parquet(?, "
                "hive_partitioning=true) WHERE strategy_id='aigu2' AND code='600519'",
                [str((out / "score_cache" / "**" / "*.parquet").as_posix())]).fetchone()
        finally:
            con.close()
        self.assertIsNotNone(row)
        self.assertEqual(77.0, row[0])
        self.assertEqual({"PE": 12.5, "PB": 2.5}, json.loads(row[1]))
        self.assertEqual({"aigu2": 0.9}, json.loads(row[2]))
        self.assertEqual({"aigu2": ["ROE"]}, json.loads(row[3]))
        self.assertEqual({"aigu2": {"ROE": 0.2}}, json.loads(row[4]))

        old_app = os.environ.get("HARNESS_DATA_DIR")
        old_data = os.environ.get("HARNESS_HOME")
        old_ana = os.environ.get("HARNESS_ANALYTICS_DIR")
        try:
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            os.environ["HARNESS_HOME"] = str(self.root)
            os.environ["HARNESS_ANALYTICS_DIR"] = str(out)
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.dataset_available("factor_panel"))
            self.assertTrue(analytics_read.dataset_available("score_cache"))

            # 输出源清单变化 → 对应输出数据集 stale
            extra = (self.root / "outputs" / "factor-panel" / "v9" / "lag90" / "r2"
                     / "2024-01-04.jsonl.gz")
            with gzip.open(extra, "wt", encoding="utf-8") as f:
                f.write("{}\n")
            analytics_read.reset_cache()
            self.assertFalse(analytics_read.dataset_available("factor_panel"),
                             "factor_panel 输出清单变化应判定 stale")

            sc_file.write_text(sc_file.read_text(encoding="utf-8") + "\n", encoding="utf-8")
            analytics_read.reset_cache()
            self.assertFalse(analytics_read.dataset_available("score_cache"),
                             "score_cache 输出清单变化应判定 stale")
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_HOME", None)
            else:
                os.environ["HARNESS_HOME"] = old_data
            if old_ana is None:
                os.environ.pop("HARNESS_ANALYTICS_DIR", None)
            else:
                os.environ["HARNESS_ANALYTICS_DIR"] = old_ana
            analytics_read.reset_cache()

    def test_custom_factor_panel_export_and_freshness(self):
        import analytics_read
        import duckdb
        panels = self.root / "factors" / "values" / "panels"
        key = "a" * 64
        key_dir = panels / key
        key_dir.mkdir(parents=True)
        (key_dir / "2024-01-02.json").write_text(
            json.dumps({"600519": 1.5, "000001": 2.0}) + "\n", encoding="utf-8")

        out = self.root / "analytics_custom"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app),
               "HARNESS_HOME": str(self.root),
               "HARNESS_ANALYTICS_DIR": str(out)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "custom_factor_panel"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(2, manifest["datasets"]["custom_factor_panel"]["rowCount"])
        dm = json.loads((out / "_manifest" / "custom_factor_panel.json").read_text(encoding="utf-8"))
        self.assertEqual(["panel_key", "year"], dm["partitionBy"])
        self.assertEqual("complete", dm["status"])
        self.assertEqual(1, dm["partitionCount"])
        self.assertTrue((out / "custom_factor_panel" / f"panel_key={key}" / "year=2024"
                         / "part-00000.parquet").is_file())
        con = duckdb.connect()
        try:
            rows = con.execute(
                "SELECT panel_key, code, score FROM read_parquet(?, hive_partitioning=true) "
                "ORDER BY code",
                [str((out / "custom_factor_panel" / "**" / "*.parquet").as_posix())]).fetchall()
        finally:
            con.close()
        self.assertEqual([(key, "000001", 2.0), (key, "600519", 1.5)],
                         [(r[0], r[1], float(r[2])) for r in rows])

        # 无变化增量跳过；新增日期后 stale
        p2 = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "custom_factor_panel"],
            env=env, capture_output=True, text=True)
        self.assertEqual(p2.returncode, 0, p2.stderr)
        self.assertIn("skip custom_factor_panel: unchanged", p2.stdout)

        old_app = os.environ.get("HARNESS_DATA_DIR")
        old_data = os.environ.get("HARNESS_HOME")
        old_ana = os.environ.get("HARNESS_ANALYTICS_DIR")
        try:
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            os.environ["HARNESS_HOME"] = str(self.root)
            os.environ["HARNESS_ANALYTICS_DIR"] = str(out)
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.dataset_available("custom_factor_panel"))
            (key_dir / "2024-01-03.json").write_text(
                json.dumps({"600519": 2.5}) + "\n", encoding="utf-8")
            analytics_read.reset_cache()
            self.assertFalse(analytics_read.dataset_available("custom_factor_panel"),
                             "custom_factor_panel 输出清单变化应 stale")
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_HOME", None)
            else:
                os.environ["HARNESS_HOME"] = old_data
            if old_ana is None:
                os.environ.pop("HARNESS_ANALYTICS_DIR", None)
            else:
                os.environ["HARNESS_ANALYTICS_DIR"] = old_ana
            analytics_read.reset_cache()

    def test_minute_bars_export_and_freshness(self):
        import analytics_read
        import duckdb
        minute_dir = self.root / "store" / "minute" / "m15" / "600519"
        minute_dir.mkdir(parents=True)
        src = minute_dir / "2024-01-02.jsonl.gz"
        with gzip.open(src, "wt", encoding="utf-8") as f:
            f.write(json.dumps({"t": "09:30", "o": 10, "h": 10.2, "l": 9.9,
                                "c": 10.1, "v": 100, "to": 0.5}) + "\n")
            f.write(json.dumps({"t": "09:45", "o": 10.1, "h": 10.3, "l": 10.0,
                                "c": 10.2, "v": 200}) + "\n")

        out = self.root / "analytics_minute"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app),
               "HARNESS_HOME": str(self.root),
               "HARNESS_ANALYTICS_DIR": str(out)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "minute_bars"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(2, manifest["datasets"]["minute_bars"]["rowCount"])
        dm = json.loads((out / "_manifest" / "minute_bars.json").read_text(encoding="utf-8"))
        self.assertEqual(["period", "year"], dm["partitionBy"])
        self.assertEqual(1, dm["partitionCount"])
        con = duckdb.connect()
        try:
            rows = con.execute(
                "SELECT period, code, trade_date, time, open, close, volume, turnover_pct "
                "FROM read_parquet(?, hive_partitioning=true) ORDER BY time",
                [str((out / "minute_bars" / "**" / "*.parquet").as_posix())]).fetchall()
        finally:
            con.close()
        self.assertEqual(2, len(rows))
        first = (rows[0][0], rows[0][1], rows[0][2].isoformat() if hasattr(rows[0][2], "isoformat") else str(rows[0][2]), str(rows[0][3])[:5])
        self.assertEqual(("m15", "600519", "2024-01-02", "09:30"), first)
        self.assertAlmostEqual(10.1, float(rows[0][5]))
        self.assertEqual(200, int(rows[1][6]))
        self.assertAlmostEqual(0.0, float(rows[1][7]))

        old_app = os.environ.get("HARNESS_DATA_DIR")
        old_data = os.environ.get("HARNESS_HOME")
        old_ana = os.environ.get("HARNESS_ANALYTICS_DIR")
        try:
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            os.environ["HARNESS_HOME"] = str(self.root)
            os.environ["HARNESS_ANALYTICS_DIR"] = str(out)
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.dataset_available("minute_bars"))
            with gzip.open(minute_dir / "2024-01-03.jsonl.gz", "wt", encoding="utf-8") as f:
                f.write(json.dumps({"t": "09:30", "o": 11, "h": 11, "l": 11,
                                    "c": 11, "v": 10}) + "\n")
            analytics_read.reset_cache()
            self.assertFalse(analytics_read.dataset_available("minute_bars"),
                             "minute_bars 输出清单变化应 stale")
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_HOME", None)
            else:
                os.environ["HARNESS_HOME"] = old_data
            if old_ana is None:
                os.environ.pop("HARNESS_ANALYTICS_DIR", None)
            else:
                os.environ["HARNESS_ANALYTICS_DIR"] = old_ana
            analytics_read.reset_cache()

    def test_macro_and_research_reports_export_and_freshness(self):
        import analytics_read
        import duckdb
        db = self.app / "market.db"
        con = sqlite3.connect(db)
        con.executescript("""
            CREATE TABLE macro_series(series TEXT, period TEXT, value REAL, yoy REAL,
                mom REAL, unit TEXT, source TEXT, as_of TEXT, PRIMARY KEY(series, period));
            CREATE TABLE research_reports(info_code TEXT PRIMARY KEY, code TEXT,
                title TEXT, org TEXT, analysts TEXT, rating TEXT, rating_change TEXT,
                publish_date TEXT, industry TEXT, eps_this REAL, pe_this REAL,
                eps_next REAL, pe_next REAL, pdf_url TEXT, source TEXT, fetched_at TEXT);
        """)
        con.executemany("INSERT INTO macro_series VALUES (?,?,?,?,?,?,?,?)", [
            ("GDP", "2024-Q1", 5.0, 4.5, 0.3, "%", "test", "2024-04-15T00:00:00Z"),
            ("GDP", "2024-Q2", 5.2, 4.8, 0.5, "%", "test", "2024-07-15T00:00:00Z"),
        ])
        con.execute("INSERT INTO research_reports VALUES "
                    "('r1','600519','深度','中信','张','买入','首次','2024-05-01','白酒',"
                    "10.5,25,12,22,'http://pdf/1','eastmoney','2024-05-02T00:00:00Z')")
        con.commit()
        con.close()

        out = self.root / "analytics_lookup"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app),
               "HARNESS_HOME": str(self.root),
               "HARNESS_ANALYTICS_DIR": str(out)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "macro_series,research_reports"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(2, manifest["datasets"]["macro_series"]["rowCount"])
        self.assertEqual(1, manifest["datasets"]["research_reports"]["rowCount"])
        con = duckdb.connect()
        try:
            macro_rows = con.execute(
                "SELECT series, period, value FROM read_parquet(?) ORDER BY period",
                [str((out / "macro_series" / "part-00000.parquet").as_posix())]).fetchall()
            report_rows = con.execute(
                "SELECT info_code, code, title, publish_date, eps_this FROM read_parquet(?)",
                [str((out / "research_reports" / "part-00000.parquet").as_posix())]).fetchall()
        finally:
            con.close()
        self.assertEqual([("GDP", "2024-Q1", 5.0), ("GDP", "2024-Q2", 5.2)],
                         [(r[0], r[1], float(r[2])) for r in macro_rows])
        self.assertEqual("r1", report_rows[0][0])
        self.assertEqual("600519", report_rows[0][1])
        self.assertEqual("2024-05-01", report_rows[0][3].isoformat())
        self.assertAlmostEqual(10.5, float(report_rows[0][4]))

        old_app = os.environ.get("HARNESS_DATA_DIR")
        old_data = os.environ.get("HARNESS_HOME")
        old_ana = os.environ.get("HARNESS_ANALYTICS_DIR")
        try:
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            os.environ["HARNESS_HOME"] = str(self.root)
            os.environ["HARNESS_ANALYTICS_DIR"] = str(out)
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.dataset_available("macro_series"))
            self.assertTrue(analytics_read.dataset_available("research_reports"))
            con = sqlite3.connect(db)
            con.execute("INSERT INTO macro_series VALUES "
                        "('GDP','2024-Q3',5.1,4.9,0.4,'%','test','2024-10-15T00:00:00Z')")
            con.commit()
            con.close()
            analytics_read.reset_cache()
            self.assertFalse(analytics_read.dataset_available("macro_series"),
                             "macro_series 源表指纹变化应 stale")
            self.assertTrue(analytics_read.dataset_available("research_reports"))
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_HOME", None)
            else:
                os.environ["HARNESS_HOME"] = old_data
            if old_ana is None:
                os.environ.pop("HARNESS_ANALYTICS_DIR", None)
            else:
                os.environ["HARNESS_ANALYTICS_DIR"] = old_ana
            analytics_read.reset_cache()


    def test_diagnosis_outcomes_export_dedupes_and_skips_pending(self):
        import duckdb
        memory = self.root / "diagnosis" / "memory"
        memory.mkdir(parents=True)
        (memory / "600001_value.json").write_text(json.dumps({
            "ticker": "600001", "investStyle": "value", "market": "CN",
            "date": "2026-11-01", "decision": "BUY", "confidence": 80,
            "position": 10, "pending": False, "rawReturn": "+5.0%",
            "alphaReturn": "+2.0%", "holdingDays": "20d",
        }, ensure_ascii=False), encoding="utf-8")
        (memory / "600002_value.json").write_text(json.dumps({
            "ticker": "600002", "investStyle": "value", "market": "CN",
            "date": "2026-11-02", "decision": "SELL", "confidence": 70,
            "position": 10, "pending": False, "rawReturn": "-3.0%",
            "alphaReturn": "-1.0%", "holdingDays": "20d",
        }, ensure_ascii=False), encoding="utf-8")
        (memory / "600003_value.json").write_text(json.dumps({
            "ticker": "600003", "investStyle": "value", "market": "CN",
            "date": "2026-11-03", "decision": "BUY", "confidence": 60,
            "pending": True,
        }, ensure_ascii=False), encoding="utf-8")
        (memory / "calibration-history.jsonl").write_text(
            json.dumps({"ticker": "600001", "investStyle": "value", "market": "CN",
                        "date": "2026-11-01", "decision": "BUY", "confidence": 80,
                        "pending": False, "rawReturn": "+5.0%"}) + "\n",
            encoding="utf-8")
        out = self.root / "analytics_outcomes"
        env = {**os.environ, "HARNESS_DATA_DIR": str(self.app),
               "HARNESS_HOME": str(self.root), "HARNESS_ANALYTICS_DIR": str(out)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "diagnosis_outcomes"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        manifest = json.loads((out / "manifest.json").read_text(encoding="utf-8"))
        self.assertEqual(2, manifest["datasets"]["diagnosis_outcomes"]["rowCount"],
                         "pending 排除；归档与当前条目按 ticker/style/date/decision/rawReturn 去重")
        self.assertEqual("2026-11-02", manifest["datasets"]["diagnosis_outcomes"]["watermark"])
        con = duckdb.connect()
        try:
            rows = con.execute(
                "SELECT ticker, decision, direction, confidence, raw_return_pct,"
                " direction_hit, holding_days FROM read_parquet(?, hive_partitioning=true)"
                " ORDER BY ticker", [str((out / "diagnosis_outcomes" / "**" / "*.parquet").as_posix())]
            ).fetchall()
        finally:
            con.close()
        self.assertEqual([("600001", "BUY", "long", 80, 5.0, True, 20),
                          ("600002", "SELL", "short", 70, -3.0, True, 20)], rows)

        proc2 = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--out", str(out), "--datasets", "diagnosis_outcomes"],
            env=env, capture_output=True, text=True)
        self.assertEqual(proc2.returncode, 0, proc2.stderr)
        self.assertIn("skip diagnosis_outcomes: unchanged", proc2.stdout)


    def test_publish_dir_rolls_back_and_recovers_orphan(self):
        import analytics_export
        from unittest import mock
        target = self.root / "kline_daily"
        target.mkdir()
        (target / "marker").write_text("old", encoding="utf-8")
        tmp = self.root / ".tmp-kline_daily-fault"
        tmp.mkdir()
        (tmp / "marker").write_text("new", encoding="utf-8")
        real_replace = os.replace

        def flaky(src, dst):
            if Path(src) == tmp:
                raise OSError("injected second rename failure")
            return real_replace(src, dst)

        with mock.patch("analytics_export.os.replace", side_effect=flaky):
            with self.assertRaises(OSError):
                analytics_export._publish_dir(tmp, target, "kline_daily")
        self.assertEqual("old", (target / "marker").read_text(encoding="utf-8"),
                         "failed swap must restore the previous dataset dir")

        target2 = self.root / "factor_daily"
        old = self.root / ".old-factor_daily-crashed"
        old.mkdir()
        (old / "marker").write_text("previous", encoding="utf-8")
        self.assertEqual(1, analytics_export._recover_orphaned_publish_dirs(self.root))
        self.assertEqual("previous", (target2 / "marker").read_text(encoding="utf-8"))
        self.assertFalse(old.exists())


if __name__ == "__main__":
    unittest.main()


class DatasetRegistrySyncTest(unittest.TestCase):
    """分析层读取型 Java 清单与 Python 导出清单必须保持 18 读取 + 1 导出账本。"""

    def test_read_and_export_registries_are_explicit(self):
        import analytics_export

        java = Path(__file__).resolve().parents[2] / "free-harness-market/src/main/java" / \
            "com/jujin/harness/market/analytics/DuckDbAnalyticsReader.java"
        text = java.read_text(encoding="utf-8")
        start = text.index("KNOWN_DATASETS = Set.of(")
        end = text.index(");", start)
        java_known = set(re.findall(r'"([a-z_]+)"', text[start:end]))
        exported = set(analytics_export.DATASETS) | set(analytics_export.OUTPUT_DATASETS)

        self.assertEqual(18, len(java_known))
        self.assertEqual({"diagnosis_outcomes"}, exported - java_known)
        self.assertLessEqual(java_known, exported)
        self.assertIn("diagnosis_outcomes", analytics_export.OUTPUT_DATASETS)
        self.assertNotIn("diagnosis_outcomes", analytics_export.DATASETS)
