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
from contextlib import contextmanager
import unittest
from datetime import date, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))

from factor_ic_study import IndustryBook, bar_at, market_calendar  # noqa: E402


@contextmanager
def sqlite_conn(path):
    """提交并显式关闭连接（Windows 下避免临时目录清理时文件被占用）。"""
    con = sqlite3.connect(path)
    try:
        yield con
        con.commit()
    except Exception:
        con.rollback()
        raise
    finally:
        con.close()


def sessions(n: int, start: date = date(2025, 1, 2)) -> list[str]:
    out = []
    day = start
    while len(out) < n:
        if day.weekday() < 5:
            out.append(day.isoformat())
        day += timedelta(days=1)
    return out


def make_market(root: Path, codes, n_days=30, price=lambda ci, i: 10 + ci + i * 0.1):
    app = root / "app"
    app.mkdir()
    db = app / "market.db"
    days = sessions(n_days)
    with sqlite_conn(db) as con:
        con.executescript("""
            CREATE TABLE kline_daily(market, code, trade_date, open, close, high, low, volume, amount, adjust);
            CREATE TABLE factor_daily(market, code, trade_date, factor);
            CREATE TABLE kline_index(code, trade_date, open, close);
        """)
        for ci, code in enumerate(codes):
            for i, day in enumerate(days):
                p = price(ci, i)
                con.execute("INSERT INTO kline_daily VALUES('CN',?,?,?,?,?,?,1000,0,'NONE')",
                            (code, day, p, p, p + 0.1, p - 0.1))
                con.execute("INSERT INTO factor_daily VALUES('CN',?,?,1)", (code, day))
        for i, day in enumerate(days):
            con.execute("INSERT INTO kline_index VALUES('SH000906',?,100,100)", (day,))
    panel = root / "panels"
    panel.mkdir()
    return app, db, days, panel


def write_panel(panel: Path, day: str, rows) -> None:
    with gzip.open(panel / f"{day}.jsonl.gz", "wt", encoding="utf-8") as f:
        for row in rows:
            f.write(json.dumps(row) + "\n")


def run_script(root: Path, app: Path, name: str, *args, out: Path | None = None):
    env = {k: v for k, v in os.environ.items() if not k.startswith("HARNESS_")}
    env.update(HARNESS_APP_DIR=str(app), HARNESS_DATA_DIR=str(root / "data"))
    command = [sys.executable, str(ROOT / "scripts" / f"{name}.py"), *args]
    if out is not None:
        command += ["--out", str(out)]
    subprocess.run(command, check=True, env=env,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return json.loads(out.read_text(encoding="utf-8")) if out else None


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
        self.assertIsNone(book.at("B", date(2025, 6, 1)))
        self.assertEqual("当前行业", book.at("B", date(2025, 6, 1), allow_current=True))


class ResearchCommandTest(unittest.TestCase):
    def test_ic_command_horizons_are_independent(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            codes = ("000001", "000002", "000003")
            app, _, days, panel = make_market(root, codes, n_days=6)
            write_panel(panel, days[0], [
                {"c": code, "st": False, "bse": False, "lq": True,
                 "f": {"STABILITY": 10 * (i + 1)}} for i, code in enumerate(codes)])
            rows = run_script(root, app, "factor_ic_study",
                              "--from", days[0], "--to", days[0], "--min-n", "3",
                              "--panel-dir", str(panel), out=root / "ic.json")
            item = next(r for r in rows if r["factor"] == "STABILITY")
            self.assertEqual(1, item["dates5"], "5 日标签应独立可用")
            self.assertEqual(0, item["dates10"], "10 日终点缺失不能伪造")
            self.assertEqual(0, item["dates20"])
            self.assertTrue((root / "ic.json.meta.json").exists())

    def test_neutral_ic_excludes_unknown_industry(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            codes = tuple(f"{i:06d}" for i in range(1, 41))
            app, _, days, panel = make_market(root, codes, n_days=21)
            rows = [{"c": code, "st": False, "bse": False, "lq": True,
                     "f": {"STABILITY": i + 1}} for i, code in enumerate(codes)]
            write_panel(panel, days[0], rows)
            cache = app / "cache"
            cache.mkdir()
            (cache / "stock_info.jsonl").write_text("".join(
                json.dumps({"code": code, "industry": "A" if i < 20 else "B"}) + "\n"
                for i, code in enumerate(codes)), encoding="utf-8")
            no_labels = run_script(root, app, "factor_neutral_ic",
                                   "--from", days[0], "--to", days[0], "--min-n", "3",
                                   "--panel-dir", str(panel), out=root / "n1.json")
            item = next(r for r in no_labels if r["factor"] == "STABILITY")
            self.assertIsNone(item["industry"][0], "只有当前行业时不得产出历史行业中性 IC")
            self.assertEqual(len(codes), item["unknownIndustrySamples"])

            (cache / "stock_info_history.jsonl").write_text("".join(
                json.dumps({"code": code, "industry": "A" if i < 20 else "B",
                            "effectiveFrom": days[1] if i == 0 else days[0]}) + "\n"
                for i, code in enumerate(codes)), encoding="utf-8")
            known = run_script(root, app, "factor_neutral_ic",
                               "--from", days[0], "--to", days[0], "--min-n", "3",
                               "--panel-dir", str(panel), out=root / "n2.json")
            item = next(r for r in known if r["factor"] == "STABILITY")
            self.assertIsNotNone(item["industry"][0], "有行业标签应计算行业中性 IC")
            self.assertEqual(1, item["unknownIndustrySamples"], "信号日后才生效的行业仍属未知")

    def test_exposure_report_groups_by_industry_and_size(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            app, _, days, panel = make_market(root, ("000001", "000002", "000003"), n_days=5)
            scores = root / "scores.jsonl"
            scores.write_text("".join(json.dumps({
                "code": code,
                "industry": "银行" if code != "000003" else "制造",
                "factorContributions": {"value": {"REV_GROWTH": 0.2, "SECTOR_EARNINGS": 0.1,
                                                   "TRUE_PROFIT": 0.3, "CASH_QUALITY": 0.2,
                                                   "ROE": 0.1}}} ) + "\n"
                for code in ("000001", "000002", "000003")), encoding="utf-8")
            write_panel(panel, days[0], [
                {"c": code, "st": False, "bse": False, "lq": True,
                 "f": {"ASSET_SCALE": scale}} for code, scale in
                (("000001", 10), ("000002", 20), ("000003", 30))])
            out = root / "exposure.json"
            env = {k: v for k, v in os.environ.items() if not k.startswith("HARNESS_")}
            env.update(HARNESS_APP_DIR=str(app), HARNESS_DATA_DIR=str(root / "data"))
            subprocess.run([sys.executable, str(ROOT / "scripts/factor_exposure_report.py"),
                            "--strategy", "value", "--date", days[0],
                            "--scores", str(scores), "--panel", str(panel),
                            "--out", str(out)], check=True, env=env,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            report = json.loads(out.read_text(encoding="utf-8"))
            self.assertEqual(3, report["withContributions"])
            self.assertIn("银行", report["byIndustry"])
            self.assertTrue(report["bySizeQuintile"])
            self.assertIn("REV_GROWTH~SECTOR_EARNINGS", report["duplicateExposure"])
            self.assertTrue(report["byMarketState"])

    def test_portfolio_missing_exit_keeps_weight_and_order_neutral(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            codes = tuple(f"{i:06d}" for i in range(1, 41))
            app, db, days, panel = make_market(root, codes, n_days=20)
            with sqlite_conn(db) as con:
                # 第一只从 10 涨到 11（+10%），第二只全程 10（0%）
                con.execute("UPDATE kline_daily SET open=10, close=10 WHERE code=?", (codes[0],))
                con.execute("UPDATE kline_daily SET close=11 WHERE code=? AND trade_date=?",
                            (codes[0], days[5]))
                con.execute("UPDATE kline_daily SET open=10, close=10 WHERE code=?", (codes[1],))
                con.execute("UPDATE kline_index SET close=102 WHERE trade_date=?", (days[5],))
            high = {"STABILITY": 100, "DIVIDEND": 100, "CASH_QUALITY": 100,
                    "ACCUMULATION": 100, "PB": 0, "PRICE52W": 0, "MOMENTUM": 0,
                    "CHIP_PROFIT": 0, "PS": 0, "REVERSAL": 0, "PE": 0}
            low = {k: 50 for k in high}
            rows = [{"c": codes[0], "st": False, "bse": False, "lq": True, "f": high},
                    {"c": codes[1], "st": False, "bse": False, "lq": True, "f": high}]
            rows += [{"c": code, "st": False, "bse": False, "lq": True, "f": low}
                     for code in codes[2:]]
            write_panel(panel, days[0], rows)
            complete = run_script(root, app, "factor_portfolio_study",
                                  "--from", days[0], "--to", days[0], "--top", "2",
                                  "--panel-dir", str(panel), out=root / "p1.json")["2"]
            self.assertAlmostEqual(0.048, complete["total"], places=3)
            self.assertAlmostEqual(0.02, complete["bench"])
            self.assertEqual(days[6], complete["nextCashDate"])

            # 交换面板行序后结果必须相同（必须在删除行情前运行）
            write_panel(panel, days[0], list(reversed(rows)))
            swapped = run_script(root, app, "factor_portfolio_study",
                                 "--from", days[0], "--to", days[0], "--top", "2",
                                 "--panel-dir", str(panel), out=root / "p3.json")["2"]
            self.assertEqual(complete["total"], swapped["total"])
            self.assertEqual(complete["periods"], swapped["periods"])

            with sqlite_conn(db) as con:
                con.execute("DELETE FROM kline_daily WHERE code=? AND trade_date>=?",
                            (codes[1], days[4]))
            incomplete = run_script(root, app, "factor_portfolio_study",
                                    "--from", days[0], "--to", days[0], "--top", "2",
                                    "--panel-dir", str(panel), out=root / "p2.json")["2"]
            self.assertLess(incomplete["total"], 0.06, "缺退出价不得把权重分给另一只")
            self.assertGreater(incomplete["total"], 0.045)
            self.assertGreater(incomplete["unvaluedPeriods"], 0)
            self.assertLessEqual(incomplete["minCoverage"], 0.5)


if __name__ == "__main__":
    unittest.main()
