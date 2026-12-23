import gzip
import json
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from datetime import date, timedelta


SCRIPT = Path(__file__).resolve().parents[1] / "factor_portfolio_study.py"


class PortfolioBenchmarkTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.db = sqlite3.connect(self.root / "market.db")
        self.addCleanup(self.db.close)
        self.db.executescript("""
            CREATE TABLE kline_index(code, trade_date, open REAL, close REAL);
            CREATE TABLE kline_daily(market, code, trade_date, open REAL, close REAL);
            CREATE TABLE factor_daily(market, code, trade_date, factor REAL);
        """)
        self.days = []
        day = date(2023, 1, 2)
        while len(self.days) < 207:
            if day.weekday() < 5:
                self.days.append(day.isoformat())
            day += timedelta(days=1)
        self.signal = self.days[199]
        self.db.executemany("INSERT INTO kline_index VALUES ('SH000906', ?, 100, ?)",
                            [(day, 101 if day == self.signal else 100)
                             for day in self.days])
        self.db.execute("UPDATE kline_index SET close = 120 WHERE trade_date = ?",
                        (self.days[204],))
        self.write_panel(self.signal)
        for day, price in ((self.days[200], 10), (self.days[204], 11)):
            self.db.executemany("INSERT INTO kline_daily VALUES ('CN', ?, ?, ?, ?)",
                                [(str(i), day, price, price) for i in range(20)])
            self.db.executemany("INSERT INTO factor_daily VALUES ('CN', ?, ?, 1)",
                                [(str(i), day) for i in range(20)])

    def write_panel(self, day):
        with gzip.open(self.root / f"{day}.jsonl.gz", "wt", encoding="utf-8") as panel:
            for i in range(20):
                factors = dict.fromkeys(("STABILITY", "DIVIDEND", "CASH_QUALITY", "ACCUMULATION"), i)
                panel.write(json.dumps({"c": str(i), "f": factors}) + "\n")

    def study(self, market_filter="ma200", end=None, top=("1",)):
        self.db.commit()
        output = self.root / "result.json"
        process = subprocess.run(
            [sys.executable, str(SCRIPT), "--from", self.signal, "--to", end or self.signal,
             "--step", "1", "--top", *top, "--filter", market_filter,
             "--panel-dir", str(self.root), "--out", str(output)],
            env={**os.environ, "HARNESS_DATA_DIR": str(self.root)},
            text=True, capture_output=True,
        )
        return process, json.loads(output.read_text())["1"] if process.returncode == 0 else None

    def test_first_signal_uses_199_prior_closes_and_its_own_close(self):
        run, result = self.study()
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertAlmostEqual(result["total"], 0.098)
        self.assertAlmostEqual(result["bench_timed"], 0.20)
        self.db.execute("UPDATE kline_index SET close = 99.99 WHERE trade_date = ?", (self.signal,))
        self.db.execute("UPDATE kline_index SET close = 1 WHERE trade_date = ?", (self.days[200],))
        run, result = self.study()
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(result["total"], 0)
        self.assertEqual(result["bench_timed"], 0)
        self.assertAlmostEqual(result["bench"], 0.20)

    def test_insufficient_history_is_diagnosed_only_when_ma_requested(self):
        self.db.execute("DELETE FROM kline_index WHERE trade_date = ?", (self.days[0],))
        run, _ = self.study()
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("200 valid closes through " + self.signal, run.stderr)
        run, result = self.study(market_filter="none")
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertAlmostEqual(result["total"], 0.098)

    def test_invalid_close_inside_ma_window_is_diagnosed(self):
        self.db.execute("UPDATE kline_index SET close = NULL WHERE trade_date = ?", (self.days[0],))
        run, _ = self.study()
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("200 valid closes through " + self.signal, run.stderr)

    def test_missing_signal_and_invalid_benchmark_exit_are_diagnosed(self):
        self.db.execute("UPDATE kline_index SET close = 0 WHERE trade_date = ?", (self.days[204],))
        run, _ = self.study(market_filter="none")
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("invalid benchmark price on " + self.days[204], run.stderr)
        self.db.execute("DELETE FROM kline_index WHERE trade_date = ?", (self.signal,))
        run, _ = self.study(market_filter="none")
        self.assertNotEqual(run.returncode, 0)
        self.assertIn("missing SH000906 index on signal date " + self.signal, run.stderr)

    def test_incomplete_tail_retains_completed_window(self):
        tail = self.days[205]
        self.write_panel(tail)
        run, result = self.study(end=tail)
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(result["incompleteHorizonFrom"], tail)
        self.assertEqual(result["status"], "incomplete_tail")
        self.assertEqual(result["periods"], 1)
        self.assertAlmostEqual(result["total"], 0.098)

    def test_only_incomplete_horizon_has_null_metrics_for_each_requested_top(self):
        self.db.execute("DELETE FROM kline_index WHERE trade_date > ?", (self.days[203],))
        run, _ = self.study(top=("1", "5"))
        self.assertEqual(run.returncode, 0, run.stderr)
        results = json.loads((self.root / "result.json").read_text())
        self.assertEqual(set(results), {"1", "5"})
        for result in results.values():
            self.assertEqual(result["incompleteHorizonFrom"], self.signal)
            self.assertEqual(result["status"], "incomplete_horizon")
            self.assertEqual(result["periods"], 0)
            for key in ("total", "ann", "mdd", "sharpe", "bench", "bench_timed", "minCoverage"):
                self.assertIsNone(result[key])

    def test_empty_panel_set_has_explicit_status(self):
        (self.root / f"{self.signal}.jsonl.gz").unlink()
        run, result = self.study()
        self.assertEqual(run.returncode, 0, run.stderr)
        self.assertEqual(result["status"], "no_panels")
        self.assertEqual(result["periods"], 0)
        self.assertIsNone(result["incompleteHorizonFrom"])
        self.assertIsNone(result["total"])

    def test_nonpositive_top_is_rejected(self):
        for invalid in ("0", "-2"):
            with self.subTest(top=invalid):
                run, _ = self.study(top=("1", invalid))
                self.assertEqual(run.returncode, 2)
                self.assertIn("--top values must be positive", run.stderr)


if __name__ == "__main__":
    unittest.main()
