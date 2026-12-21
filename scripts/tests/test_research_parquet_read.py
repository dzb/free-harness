"""研究脚本读取 Parquet 分析层回归：导出后删除 SQLite/JSONL/gz 源，脚本仍应成功。"""
import gzip
import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from datetime import date, timedelta
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPTS))


def weekdays(start: date, count: int):
    out, d = [], start
    while len(out) < count:
        if d.weekday() < 5:
            out.append(d)
        d += timedelta(days=1)
    return out


class ResearchParquetReadTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.app = self.root / "app"
        self.app.mkdir()
        self.days = weekdays(date(2024, 1, 2), 130)
        self.start = self.days[40]
        self.end = self.days[60]
        self.codes = [f"{i:06d}" for i in range(1, 51)]
        self._build_sources()

    def _build_sources(self):
        db = self.app / "market.db"
        con = sqlite3.connect(db)
        con.executescript("""
            CREATE TABLE kline_daily(market CHAR(2), code CHAR(6), trade_date DATE,
                open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),
                close DECIMAL(12,4), volume BIGINT, amount DECIMAL(20,4), adjust VARCHAR(4));
            CREATE TABLE factor_daily(market CHAR(2), code CHAR(6), trade_date DATE,
                factor DECIMAL(12,8));
            CREATE TABLE kline_index(code CHAR(12), trade_date DATE,
                open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),
                close DECIMAL(12,4), volume BIGINT);
            CREATE TABLE stock_enrichment(market CHAR(2), code CHAR(6), industry TEXT,
                concept_tags TEXT, enriched_at TEXT, updated_at TIMESTAMP);
            CREATE TABLE stock_industry_history(market CHAR(2), code CHAR(6),
                industry VARCHAR(64), concept_tags TEXT, effective_date DATE,
                source VARCHAR(32), created_at TIMESTAMP);
        """)
        for ci, code in enumerate(self.codes):
            for di, d in enumerate(self.days):
                p = 10 + ci * 0.5 + di * 0.05
                con.execute("INSERT INTO kline_daily VALUES (?,?,?,?,?,?,?,?,?,?)",
                            ("CN", code, d.isoformat(), p, p + 0.1, p - 0.1, p + 0.03,
                             1000 + di, 0, "NONE"))
                con.execute("INSERT INTO factor_daily VALUES (?,?,?,?)",
                            ("CN", code, d.isoformat(), 1.0))
            con.execute("INSERT INTO stock_enrichment VALUES (?,?,?,?,?,?)",
                        ("CN", code, "行业A" if ci < 25 else "行业B", "[]",
                         "2024-01-01T00:00:00Z", "2024-01-01T00:00:00Z"))
            con.execute("INSERT INTO stock_industry_history VALUES (?,?,?,?,?,?,?)",
                        ("CN", code, "行业A" if ci < 25 else "行业B", "[]",
                         "2023-12-01", "test", "2023-12-01T00:00:00Z"))
        for di, d in enumerate(self.days):
            px = 100 + di * 0.1
            con.execute("INSERT INTO kline_index VALUES (?,?,?,?,?,?,?)",
                        ("SH000906", d.isoformat(), px, px + 0.2, px - 0.2, px + 0.1, 100000))
        con.commit()
        con.close()

        panel = self.app / "outputs" / "factor-panel" / "v9" / "lag90" / "r2"
        panel.mkdir(parents=True)
        for di, d in enumerate(self.days):
            if not (self.start <= d <= self.end):
                continue
            with gzip.open(panel / f"{d.isoformat()}.jsonl.gz", "wt", encoding="utf-8") as f:
                for ci, code in enumerate(self.codes):
                    fac = {
                        "STABILITY": di + ci,
                        "DIVIDEND": ci * 0.1 + di * 0.01,
                        "CASH_QUALITY": 100 - ci,
                        "ACCUMULATION": (ci % 5) * 2 + di * 0.1,
                        "ASSET_SCALE": ci * 10.0,
                        "MOMENTUM": (ci % 7) * 0.3,
                    }
                    f.write(json.dumps({"c": code, "f": fac, "lq": True, "st": False,
                                        "bse": False}) + "\n")

        env = {**os.environ, "HARNESS_APP_DIR": str(self.app),
               "HARNESS_DATA_DIR": str(self.app)}
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / "analytics_export.py"),
             "--db", str(db), "--out", str(self.app / "analytics" / "v1"),
             "--outputs", str(self.app / "outputs"),
             "--datasets", "kline_daily,factor_daily,kline_index,stock_enrichment,"
                           "stock_industry_history,factor_panel"],
            env=env, capture_output=True, text=True)
        self.assertEqual(0, proc.returncode, proc.stderr)

        # 删除所有旧数据源：研究脚本只能从 Parquet 分析层取数。
        db.unlink()
        import shutil
        shutil.rmtree(self.app / "outputs")

        scores = self.app / "scores.jsonl"
        scores.write_text("".join(json.dumps({
            "code": code, "name": code, "industry": "行业A",
            "factorContributions": {"value": {
                "STABILITY": 0.1 + i * 0.01, "DIVIDEND": 0.2,
                "CASH_QUALITY": 0.3, "ACCUMULATION": 0.4, "REV_GROWTH": 0.5,
                "SECTOR_EARNINGS": 0.5, "TRUE_PROFIT": 0.6, "ROE": 0.6}},
        }) + "\n" for i, code in enumerate(self.codes)), encoding="utf-8")
        self.scores = scores

    def run_script(self, name, *args):
        env = {**os.environ, "HARNESS_APP_DIR": str(self.app),
               "HARNESS_DATA_DIR": str(self.app)}
        return subprocess.run(
            [sys.executable, str(SCRIPTS / name), *args],
            env=env, capture_output=True, text=True)

    def test_research_scripts_read_parquet_after_sources_removed(self):
        out = self.root / "out"
        out.mkdir()
        common = ["--from", self.start.isoformat(), "--to", self.end.isoformat(),
                  "--step", "3", "--min-n", "5"]

        p = self.run_script("factor_ic_study.py", *common,
                            "--out", str(out / "ic.json"))
        self.assertEqual(0, p.returncode, p.stderr)
        ic = json.loads((out / "ic.json").read_text(encoding="utf-8"))
        self.assertTrue(any(r["dates5"] > 0 for r in ic), ic)
        meta = json.loads((out / "ic.json.meta.json").read_text(encoding="utf-8"))
        self.assertEqual("parquet", meta["panelBackend"])

        p = self.run_script("factor_neutral_ic.py", *common,
                            "--out", str(out / "neutral.json"))
        self.assertEqual(0, p.returncode, p.stderr)
        neutral = json.loads((out / "neutral.json").read_text(encoding="utf-8"))
        self.assertTrue(any(r["industryDays"] > 0 for r in neutral), neutral)
        nmeta = json.loads((out / "neutral.json.meta.json").read_text(encoding="utf-8"))
        self.assertEqual("parquet", nmeta["panelBackend"])

        p = self.run_script("factor_portfolio_study.py",
                            "--from", self.start.isoformat(), "--to", self.end.isoformat(),
                            "--step", "3", "--top", "5", "--neutral", "industry",
                            "--out", str(out / "port.json"))
        self.assertEqual(0, p.returncode, p.stderr)
        port = json.loads((out / "port.json").read_text(encoding="utf-8"))
        self.assertEqual("ok", port["5"]["status"], port["5"])
        self.assertGreater(port["5"]["periods"], 0)
        pmeta = json.loads((out / "port.json.meta.json").read_text(encoding="utf-8"))
        self.assertEqual("parquet", pmeta["panelBackend"])

        # 因子暴露报告：因子面板 + 指数行情均来自 Parquet（无 --panel/--db）
        p = self.run_script("factor_exposure_report.py", "--strategy", "value",
                            "--date", self.end.isoformat(),
                            "--scores", str(self.scores),
                            "--out", str(out / "exposure.json"))
        self.assertEqual(0, p.returncode, p.stderr)
        exposure = json.loads((out / "exposure.json").read_text(encoding="utf-8"))
        self.assertIn(exposure["marketRegime"], ("BULL", "BEAR"))
        self.assertGreater(exposure["bySizeQuintile"].get("0", {}).get("count", 0), 0)
        self.assertGreater(exposure["byIndustry"].get("行业A", {}).get("count", 0), 0)


    def test_stale_source_fingerprint_falls_back_to_old_source(self):
        import analytics_read
        old_app = os.environ.get("HARNESS_APP_DIR")
        old_data = os.environ.get("HARNESS_DATA_DIR")
        try:
            os.environ["HARNESS_APP_DIR"] = str(self.app)
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            analytics_read.reset_cache()
            # setUp 已删除 market.db：无法计算源指纹 → 视为可验证性不足但保持可用
            self.assertTrue(analytics_read.load_bars(self.start, self.end))

            # 重建一个与 manifest 指纹不同的 market.db（只看行数/最大日期即可判定 stale）
            db = self.app / "market.db"
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE kline_daily(market CHAR(2), code CHAR(6), trade_date DATE,"
                        " open DECIMAL(12,4), high DECIMAL(12,4), low DECIMAL(12,4),"
                        " close DECIMAL(12,4), volume BIGINT, amount DECIMAL(20,4),"
                        " adjust VARCHAR(4))")
            con.execute("INSERT INTO kline_daily VALUES"
                        " ('CN','600001','2024-05-06',10,11,9,10,100,1000,'NONE')")
            con.commit()
            con.close()
            analytics_read.reset_cache()
            self.assertIsNone(analytics_read.load_bars(self.start, self.end),
                              "源库指纹变化后 auto 应判定 stale 并回退旧数据源")
            self.assertFalse(analytics_read.dataset_available("kline_daily"))
            self.assertTrue(analytics_read.dataset_available("factor_panel"),
                            "无 sourceFingerprint 的面板数据集不应被误判 stale")

            db.unlink()
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.load_bars(self.start, self.end),
                            "源库缺失（无法比对）时保持可用")
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_APP_DIR", None)
            else:
                os.environ["HARNESS_APP_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_data
            analytics_read.reset_cache()


    def test_corrupt_manifest_or_parquet_invalidates_dataset_for_readers(self):
        import analytics_read
        old_app = os.environ.get("HARNESS_APP_DIR")
        old_data = os.environ.get("HARNESS_DATA_DIR")
        try:
            os.environ["HARNESS_APP_DIR"] = str(self.app)
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            analytics_read.reset_cache()
            bars = analytics_read.load_bars(self.start, self.end)
            self.assertTrue(bars, "合法 manifest 应可读取 Parquet")

            dm_path = self.app / "analytics" / "v1" / "_manifest" / "kline_daily.json"
            dm = json.loads(dm_path.read_text(encoding="utf-8"))
            dm["status"] = "partial"
            dm_path.write_text(json.dumps(dm), encoding="utf-8")
            analytics_read.reset_cache()
            self.assertIsNone(analytics_read.load_bars(self.start, self.end),
                              "dataset status!=complete 应回退旧数据源")
            self.assertFalse(analytics_read.dataset_available("kline_daily"))

            dm["status"] = "complete"
            dm_path.write_text(json.dumps(dm), encoding="utf-8")
            analytics_read.reset_cache()
            self.assertTrue(analytics_read.load_bars(self.start, self.end))

            # 翻转分区文件字节（size 不变）→ sha256 校验失败
            part = dm["partitions"][0]["path"]
            fp = self.app / "analytics" / "v1" / part
            raw = bytearray(fp.read_bytes())
            raw[0] ^= 0x55
            fp.write_bytes(raw)
            analytics_read.reset_cache()
            self.assertIsNone(analytics_read.load_bars(self.start, self.end),
                              "sha256 不匹配应回退旧数据源")
            self.assertFalse(analytics_read.dataset_available("kline_daily"))
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_APP_DIR", None)
            else:
                os.environ["HARNESS_APP_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_data
            analytics_read.reset_cache()

    def test_daily_rows_reads_parquet_for_distribution_validation(self):
        import analytics_read
        old_app = os.environ.get("HARNESS_APP_DIR")
        old_data = os.environ.get("HARNESS_DATA_DIR")
        old_ana = os.environ.get("HARNESS_ANALYTICS_DIR")
        try:
            os.environ["HARNESS_APP_DIR"] = str(self.app)
            os.environ["HARNESS_DATA_DIR"] = str(self.app)
            os.environ["HARNESS_ANALYTICS_DIR"] = str(self.app / "analytics" / "v1")
            analytics_read.reset_cache()
            rows = analytics_read.daily_rows(self.start, self.end)
            self.assertIsNotNone(rows)
            self.assertTrue(rows)
            self.assertEqual(7, len(rows[0]))
            self.assertEqual(self.codes[0], rows[0][0])
            self.assertTrue(self.start.isoformat() <= rows[0][1] <= self.end.isoformat())
            codes = {r[0] for r in rows}
            self.assertEqual(set(self.codes), codes)
        finally:
            if old_app is None:
                os.environ.pop("HARNESS_APP_DIR", None)
            else:
                os.environ["HARNESS_APP_DIR"] = old_app
            if old_data is None:
                os.environ.pop("HARNESS_DATA_DIR", None)
            else:
                os.environ["HARNESS_DATA_DIR"] = old_data
            if old_ana is None:
                os.environ.pop("HARNESS_ANALYTICS_DIR", None)
            else:
                os.environ["HARNESS_ANALYTICS_DIR"] = old_ana
            analytics_read.reset_cache()


if __name__ == "__main__":
    unittest.main()
