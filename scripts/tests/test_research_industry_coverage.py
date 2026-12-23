"""Exercise historical classification and coverage through the research CLIs."""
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


class ResearchIndustryCoverageTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.panel = self.root / "panel"
        self.panel.mkdir()
        cache = self.root / "cache"
        cache.mkdir()

        start = date(2024, 1, 2)
        self.days = [(start + timedelta(days=i)).isoformat() for i in range(27)]
        codes = [f"{i:06}" for i in range(20)]
        # Only the second signal has dated classifications. Current classifications cover both.
        for name in ("stock_info.jsonl", "stock_info_history.jsonl"):
            with (cache / name).open("w") as out:
                for code in codes:
                    row = {"code": code, "industry": "A"}
                    if name == "stock_info_history.jsonl":
                        row["effectiveFrom"] = self.days[6]
                    print(json.dumps(row), file=out)
        for d in (self.days[0], self.days[6]):
            with gzip.open(self.panel / f"{d}.jsonl.gz", "wt") as out:
                for i, code in enumerate(codes):
                    factors = dict.fromkeys(("STABILITY", "DIVIDEND", "CASH_QUALITY", "ACCUMULATION"), i)
                    print(json.dumps({"c": code, "f": factors}), file=out)

        db = sqlite3.connect(self.root / "market.db")
        self.addCleanup(db.close)
        db.executescript("""
            CREATE TABLE kline_index (code, trade_date, open, close);
            CREATE TABLE kline_daily (market, code, trade_date, open, close);
            CREATE TABLE factor_daily (market, code, trade_date, factor);
        """)
        # A long, higher-price prehistory makes the MA200 filter hold cash on both signals.
        history = [(start - timedelta(days=i)).isoformat() for i in range(1, 210)]
        db.executemany("INSERT INTO kline_index VALUES ('SH000906', ?, 100, 120)", [(d,) for d in history])
        for d in self.days:
            db.execute("INSERT INTO kline_index VALUES ('SH000906', ?, 100, 101)", (d,))
            for i, code in enumerate(codes):
                if i == 19 and d == self.days[11]:
                    continue  # Missing exit price only on the second five-session holding period.
                db.execute("INSERT INTO kline_daily VALUES ('CN', ?, ?, 100, ?)", (code, d, 101 + i))
                db.execute("INSERT INTO factor_daily VALUES ('CN', ?, ?, 1)", (code, d))
        db.commit()

    def run_study(self, script, *options, end=None):
        out = self.root / "result.json"
        proc = subprocess.run(
            [sys.executable, str(SCRIPTS / script), "--from", self.days[0], "--to", end or self.days[6],
             "--panel-dir", str(self.panel), "--step", "1", "--out", str(out), *options],
            env={**os.environ, "HARNESS_DATA_DIR": str(self.root)}, check=True,
            capture_output=True, text=True,
        )
        return json.loads(out.read_text()), json.loads(Path(str(out) + ".meta.json").read_text()), proc.stdout

    def test_gap_invalidates_full_span_metrics_and_preserves_benchmark(self):
        result, meta, _ = self.run_study("factor_portfolio_study.py", "--neutral", "industry", "--top", "25")
        top = result["25"]
        self.assertEqual(top["status"], "insufficient_scores")
        self.assertEqual(top["periods"], 2)
        self.assertEqual(top["unscoreableDates"],
                         [{"signalDate": self.days[0], "panelCandidates": 20, "candidatesWithIndustry": 0}])
        for name in ("total", "ann", "mdd", "sharpe"):
            self.assertIsNone(top[name])
        self.assertAlmostEqual(top["bench"], 1.01 ** 2 - 1)
        self.assertEqual(top["marketFilterCashPeriods"], 0)
        self.assertEqual(top["unvaluedPeriods"], 1)
        self.assertEqual(top["missingPricePositions"], 1)
        self.assertEqual(top["unfilledSlots"], 5)
        self.assertAlmostEqual(top["minCoverage"], 19 / 25)
        self.assertFalse(meta["currentIndustryFallback"])

    def test_current_fallback_opt_in_scores_the_earlier_period(self):
        result, meta, _ = self.run_study("factor_portfolio_study.py", "--neutral", "industry", "--top", "25",
                                         "--allow-current-industry-fallback")
        top = result["25"]
        self.assertEqual(top["status"], "ok")
        self.assertEqual(top["unscoreableDates"], [])
        self.assertEqual(top["unfilledSlots"], 10)
        self.assertGreater(top["total"], 0)
        self.assertTrue(meta["currentIndustryFallback"])
        self.assertIn("look-ahead", meta["fallbackWarning"])

    def test_intentional_cash_needs_no_scores_or_stock_prices(self):
        result, _, _ = self.run_study("factor_portfolio_study.py", "--neutral", "both",
                                      "--filter", "ma200", "--top", "25")
        top = result["25"]
        self.assertEqual(top["marketFilterCashPeriods"], 2)
        self.assertEqual(top["unvaluedPeriods"], 0)
        self.assertEqual(top["unfilledSlots"], 0)
        self.assertIsNone(top["minCoverage"])
        self.assertEqual(top["total"], 0)
        self.assertEqual(top["bench_timed"], 0)
        self.assertEqual(top["unscoreableDates"], [])

    def test_ic_reports_missing_industry_days_in_console_and_json(self):
        rows, meta, stdout = self.run_study("factor_neutral_ic.py", "--min-n", "20", end=self.days[0])
        row = next(r for r in rows if r["factor"] == "DIVIDEND")
        self.assertAlmostEqual(row["raw"][0], 1.0)
        self.assertEqual(row["unknownIndustrySamples"], 20)
        self.assertEqual(row["industryDays"], 0)
        self.assertEqual(row["industry"], [None, None, None])
        console_row = next(line for line in stdout.splitlines() if line.startswith("DIVIDEND")).split()
        self.assertEqual(console_row[-3:], ["-", "-", "0"])
        self.assertIn("stock_info_history.jsonl", meta["industrySource"])

        later_rows, _, _ = self.run_study("factor_neutral_ic.py", "--min-n", "20")
        later = next(r for r in later_rows if r["factor"] == "DIVIDEND")
        self.assertEqual(later["industryDays"], 1)
        self.assertAlmostEqual(later["industry"][0], 1.0)


if __name__ == "__main__":
    unittest.main()
