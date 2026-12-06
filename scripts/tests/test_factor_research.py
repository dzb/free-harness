"""Research command regression tests (pure Python, no network).

Run: python3 -m unittest discover -s scripts/tests
"""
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

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))

from factor_ic_study import IndustryBook, bar_at, market_calendar  # noqa: E402


class ResearchHelpersTest(unittest.TestCase):
    def test_market_calendar_and_bar_lookup(self):
        bars = {
            "A": (["2025-01-02", "2025-01-03"], [10.0, 11.0], [10.5, 11.5]),
            "B": (["2025-01-02", "2025-01-06"], [20.0, 21.0], [20.5, 21.5]),
        }
        cal = market_calendar(bars)
        self.assertEqual(["2025-01-02", "2025-01-03", "2025-01-06"], cal)
        self.assertEqual((11.0, 11.5), bar_at(bars["A"], "2025-01-03"))
        self.assertIsNone(bar_at(bars["A"], "2025-01-06"), "停牌日不能顺延下标")

    def test_industry_book_uses_effective_date(self):
        book = IndustryBook(
            {"A": "当前行业", "B": "当前行业"},
            {"A": [(date(2024, 1, 1), "旧行业"), (date(2025, 1, 1), "新行业")]},
        )
        self.assertEqual("旧行业", book.at("A", date(2024, 6, 1)))
        self.assertEqual("新行业", book.at("A", date(2025, 6, 1)))
        self.assertEqual("当前行业", book.at("B", date(2025, 6, 1)))


class ResearchCommandTest(unittest.TestCase):
    def test_ic_command_honors_calendar_and_horizons(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app = root / "app"
            app.mkdir()
            db = app / "market.db"
            with sqlite3.connect(db) as con:
                con.executescript("""
                    CREATE TABLE kline_daily(market, code, trade_date, open, close, high, low, volume, amount, adjust);
                    CREATE TABLE factor_daily(market, code, trade_date, factor);
                    CREATE TABLE kline_index(code, trade_date, open, close);
                """)
                d0 = date(2025, 1, 2)
                days = []
                while len(days) < 30:
                    if d0.weekday() < 5:
                        days.append(d0.isoformat())
                    d0 += timedelta(days=1)
                for ci, code in enumerate(("000001", "000002", "000003")):
                    for i, d in enumerate(days):
                        price = 10 + ci + i * 0.1
                        con.execute("INSERT INTO kline_daily VALUES('CN',?,?,?,?,?,?,1000,0,'NONE')",
                                    (code, d, price, price + 0.1, price + 0.2, price - 0.1))
                        con.execute("INSERT INTO factor_daily VALUES('CN',?,?,1)", (code, d))
                    con.execute("INSERT INTO kline_index VALUES('SH000906',?,100,100)", (days[-1],))
                # panel only on the first session
                panel = root / "panels"
                panel.mkdir()
                with gzip.open(panel / f"{days[0]}.jsonl.gz", "wt", encoding="utf-8") as f:
                    for i, code in enumerate(("000001", "000002", "000003")):
                        f.write(json.dumps({"c": code, "st": False, "bse": False,
                                            "lq": True, "f": {"STABILITY": 10 * (i + 1)}}) + "\n")
            out = root / "out.json"
            env = {k: v for k, v in os.environ.items() if not k.startswith("HARNESS_")}
            env.update(HARNESS_APP_DIR=str(app), HARNESS_DATA_DIR=str(root / "data"))
            subprocess.run([sys.executable, str(ROOT / "scripts/factor_ic_study.py"),
                            "--from", days[0], "--to", days[0], "--min-n", "3",
                            "--panel-dir", str(panel), "--out", str(out)],
                           check=True, env=env, stdout=subprocess.DEVNULL)
            rows = json.loads(out.read_text(encoding="utf-8"))
            item = next(r for r in rows if r["factor"] == "STABILITY")
            self.assertEqual(1, item["dates5"])
            self.assertGreaterEqual(item["coverageRatio5"], 0)
            self.assertTrue((root / "out.json.meta.json").exists())


if __name__ == "__main__":
    unittest.main()
