"""Exercise the audit queries and report rendering on a small market database."""
import sqlite3
import sys
import tempfile
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import audit_data_consistency as audit_script


@contextmanager
def sqlite_conn(path):
    con = sqlite3.connect(path)
    try:
        yield con
        con.commit()
    except Exception:
        con.rollback()
        raise
    finally:
        con.close()


class DataConsistencyTest(unittest.TestCase):
    def test_calendar_coverage_factor_matching_and_events(self):
        days = [f"2025-01-{day:02}" for day in (2, 3, 6, 7, 8, 9, 10, 13, 14, 15, 16, 17)]
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "market.db"
            report = Path(tmp) / "audit.html"
            with sqlite_conn(db) as con:
                con.executescript("""
                    CREATE TABLE kline_index(code, trade_date);
                    CREATE TABLE kline_daily(market, code, trade_date, open, high, low, close, volume,
                        PRIMARY KEY (market, code, trade_date));
                    CREATE TABLE factor_daily(market, code, trade_date, factor REAL,
                        PRIMARY KEY (market, code, trade_date));
                    CREATE TABLE corporate_events(market, code, ex_date);
                    CREATE TABLE kline_weekly(market, code, trade_date, open, high, low, close, volume);
                    CREATE TABLE fin_data(code, publish_date);
                    CREATE TABLE data_coverage(market, code, period, last_date);
                """)
                con.executemany("INSERT INTO kline_index VALUES ('SH000001', ?)", [(d,) for d in days])
                con.executemany("INSERT INTO kline_index VALUES ('SH000906', ?)",
                                [(d,) for d in days if d != days[5]])
                insert_bar = "INSERT INTO kline_daily VALUES ('CN', ?, ?, 10, 10, 10, 10, 100)"
                for code, dates in {"A": days[:4], "B": [days[0], days[1], days[3]],
                                    "C": days[:1], "D": days[:1], "E": days[4:]}.items():
                    con.executemany(insert_bar, [(code, d) for d in dates])
                # Both A and B jump on day 1. Only B has a matching corporate event.
                factors = [("A", days[0], 1), ("A", days[1], 1.1), ("A", days[9], 1.1),
                           ("B", days[0], 1), ("B", days[1], 1.1), ("B", days[3], 1.1),
                           ("C", days[0], 0), ("X", days[0], 1), ("Y", days[0], 1)]
                factors.extend(("E", d, 1) for d in days[4:])
                con.executemany("INSERT INTO factor_daily VALUES ('CN', ?, ?, ?)", factors)
                con.execute("INSERT INTO factor_daily VALUES ('HK', 'D', ?, 1)", (days[0],))
                con.execute("INSERT INTO corporate_events VALUES ('CN', 'B', ?)", (days[1],))

            with patch.object(audit_script, "market_db", return_value=db):
                result = audit_script.audit(days[0])
                self.assertEqual([], result["index_missing_days"])
                self.assertEqual([days[5]], result["portfolio_benchmark_missing_days"])
                self.assertEqual([(days[2], 1, 50.0)], result["days_below_80pct"])
                self.assertEqual(3, result["days_factor_short"])
                self.assertEqual({(days[0], 4, 2, 50.0), (days[2], 1, 0, 100.0), (days[3], 2, 1, 50.0)},
                                 set(result["factor_short_worst"]))
                self.assertEqual({"滞后1-5日": 1, "无任何因子": 2, "同步": 2},
                                 result["factor_staleness"])
                self.assertEqual(1, result["factor_jump_without_event"])
                audit_script.html(result, str(report))
                self.assertIn("匹配同股同日正因子的日线数", report.read_text(encoding="utf-8"))

                # SH000001 单独缺失时也必须发现；SH000906 同日有数据不能掩盖。
                with sqlite_conn(db) as con:
                    con.execute("DELETE FROM kline_index WHERE code='SH000001' AND trade_date=?",
                                (days[6],))
                only_sh = audit_script.audit(days[0])
                self.assertEqual([days[6]], only_sh["index_missing_days"])
                self.assertEqual([days[5]], only_sh["portfolio_benchmark_missing_days"])
                with sqlite_conn(db) as con:
                    con.execute("INSERT INTO kline_index VALUES ('SH000001', ?)", (days[6],))

                # A completely empty factor table must still produce an actionable HTML report.
                with sqlite_conn(db) as con:
                    con.execute(insert_bar, ("B", days[2]))
                    con.execute("DELETE FROM factor_daily")
                    con.execute("DELETE FROM kline_index WHERE code='SH000001' AND trade_date=?", (days[5],))
                missing = audit_script.audit(days[0])
                self.assertEqual([days[5]], missing["index_missing_days"])
                self.assertEqual([days[5]], missing["portfolio_benchmark_missing_days"])
                self.assertEqual(0, missing["days_below_80pct_count"])
                self.assertEqual(len(days) - 1, missing["days_factor_short"])
                self.assertEqual(0, missing["factor_jump_without_event"])
                audit_script.html(missing, str(report))
                self.assertIn("存在问题", report.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
