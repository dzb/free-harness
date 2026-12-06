#!/usr/bin/env python3
"""Exercise the repository's research commands with an offline, synthetic market.

Run from the repository: python3 docs/audit-evidence/2026-12-06/factor-research-replay-2026-12-06.py
Python 3.12+ is required by scripts/factor_ic_study.py. No third-party imports.
The JSON compares paired observations. A research condition changing is not a
process error; the assertions below only validate the input/control setup.
"""
import argparse
import gzip
import json
import math
import os
from pathlib import Path
import sqlite3
import subprocess
import sys
import tempfile
from datetime import date, timedelta


def sessions():
    result = []
    day = date(2024, 1, 2)
    while len(result) < 25:
        if day.weekday() < 5:
            result.append(day.isoformat())
        day += timedelta(days=1)
    return result


def write_panel(folder, day, rows):
    folder.mkdir(parents=True, exist_ok=True)
    with gzip.open(folder / f"{day}.jsonl.gz", "wt", encoding="utf-8") as file:
        for row in rows:
            file.write(json.dumps(row) + "\n")


def build_inputs(root, days, group_size=20):
    data = root / "data"
    data.mkdir(parents=True)
    codes = [f"{i:06d}" for i in range(1, 2 * group_size + 1)]
    rows = []
    database = data / "market.db"
    with sqlite3.connect(database) as db:
        db.executescript("""
            CREATE TABLE kline_daily(market, code, trade_date, open, close);
            CREATE TABLE factor_daily(market, code, trade_date, factor);
            CREATE TABLE kline_index(code, trade_date, open, close);
        """)
        for i, code in enumerate(codes):
            group, within = divmod(i, group_size)
            label = 20 * (group + 1 - within / group_size)
            for day in days:
                db.execute("INSERT INTO kline_daily VALUES ('CN', ?, ?, 100, ?)",
                           (code, day, 100 + label))
                db.execute("INSERT INTO factor_daily VALUES ('CN', ?, ?, 1)", (code, day))
            rows.append({"c": code, "st": bool(group), "bse": False, "lq": True,
                         "f": {k: i + 1 for k in ("STABILITY", "DIVIDEND",
                                                    "CASH_QUALITY", "ACCUMULATION")}})
        db.executemany("INSERT INTO kline_index VALUES ('SH000906', ?, 100, 100)",
                       [(d,) for d in days])
    panel = root / "outputs/factor-panel/v1/lag90/r0"
    write_panel(panel, days[0], rows)
    write_panel(root / "eligible", days[0], [r for r in rows if not r["st"]])
    return database, codes, rows, panel


def execute(repo, root, days, name, *args, app_dir=None):
    output = root / f"{name}-output.json"
    output.unlink(missing_ok=True)
    env = {k: v for k, v in os.environ.items()
           if not k.startswith("HARNESS_")}
    env.update(HARNESS_DATA_DIR=str(root), PYTHONDONTWRITEBYTECODE="1")
    if app_dir is not None:
        env["HARNESS_APP_DIR"] = str(app_dir)
    command = [sys.executable, str(repo / "scripts" / f"{name}.py"),
               "--from", days[0], "--to", days[-1], "--step", "1",
               "--out", str(output), *args]
    subprocess.run(command, check=True, env=env, stdout=subprocess.DEVNULL)
    return json.loads(output.read_text(encoding="utf-8"))


def factor_result(rows):
    return next((r for r in rows if r["factor"] == "STABILITY"), {})


def observe(repo, root):
    days = sessions()
    database, codes, rows, panel = build_inputs(root, days)
    full = factor_result(execute(repo, root, days, "factor_ic_study", "--min-n", "3"))
    eligible = factor_result(execute(repo, root, days, "factor_ic_study", "--min-n", "3",
                                     "--panel-dir", str(root / "eligible")))
    short = factor_result(execute(repo, root, days[:12], "factor_ic_study", "--min-n", "3"))
    unknown = factor_result(execute(repo, root, days, "factor_neutral_ic", "--min-n", "3"))
    labels = root / "data/cache/stock_info.jsonl"
    labels.parent.mkdir()
    labels.write_text("".join(json.dumps({"code": code, "industry": str(i // 20)})
                              + "\n" for i, code in enumerate(codes)), encoding="utf-8")
    known = factor_result(execute(repo, root, days, "factor_neutral_ic", "--min-n", "3"))

    # A separate portfolio control. The two highest-scoring names are both
    # eligible at entry. One is flat, one gains 10%. Drop only future bars.
    write_panel(panel, days[0], [dict(row, st=False) for row in rows])
    with sqlite3.connect(database) as db:
        db.execute("UPDATE kline_daily SET close=100")
        db.execute("UPDATE kline_daily SET close=110 WHERE code=?", (codes[-2],))
    complete = execute(repo, root, days, "factor_portfolio_study", "--top", "2")["2"]
    with sqlite3.connect(database) as db:
        db.execute("DELETE FROM kline_daily WHERE code=? AND trade_date>=?",
                   (codes[-1], days[4]))
    incomplete = execute(repo, root, days, "factor_portfolio_study", "--top", "2").get("2", {})
    if not math.isclose(eligible["ic20"][0], -1) or not math.isclose(complete["total"], .048):
        raise ValueError("Control changed; inspect the reference population and portfolio rules")
    return {"universe_ic20": {"all_rows": full.get("ic20"), "eligible_only": eligible["ic20"]},
            "five_session_ic_with_only_12_bars": short.get("ic5"),
            "industry_ic20": {"no_labels": unknown.get("industry"), "two_groups": known["industry"]},
            "top_two_net_return": {"complete": complete["total"], "one_exit_missing": incomplete.get("total")}}


def order_control(repo, root, days):
    database, codes, rows, panel = build_inputs(root, days)
    eligible = [dict(row, st=False) for row in rows]
    earlier, later = eligible[-1], eligible[-2]
    # Only the last two codes tie for the top two slots. Both are always held.
    later["f"] = earlier["f"].copy()
    with sqlite3.connect(database) as db:
        db.execute("UPDATE kline_daily SET close=100")
        db.executemany("UPDATE kline_daily SET close=110 WHERE code=? AND trade_date=?",
                       [(code, days[i]) for code in codes[-2:] for i in (6, 9, 13)])
    write_panel(panel, days[7], eligible)

    def orders():
        result = {}
        for name, tail in (("earlier_last", [later, earlier]), ("later_last", [earlier, later])):
            write_panel(panel, days[0], eligible[:-2] + tail)
            run = execute(repo, root, days, "factor_portfolio_study", "--top", "2")["2"]
            result[name] = {"periods": run["periods"], "total": run["total"]}
        return result

    complete = orders()
    if complete["earlier_last"] != complete["later_last"] or complete["earlier_last"]["periods"] != 2:
        raise ValueError("Complete-calendar order control failed")
    with sqlite3.connect(database) as db:
        db.execute("DELETE FROM kline_daily WHERE code=? AND trade_date BETWEEN ? AND ?",
                   (later["c"], days[2], days[4]))
    return {"complete": complete, "three_missing_bars": orders(),
            "first_signal": days[0], "next_signal": days[7],
            "earlier_exit": days[6], "later_exit": days[9]}


def default_threshold_and_layout(repo, root, days):
    database, _, _, panel = build_inputs(root, days, group_size=100)
    # Both populations meet the product's default minimum of 100. Keep the
    # label, forward-return formula and factor values identical across masks.
    command = "factor_ic_study"
    def metrics(result):
        item = factor_result(result)
        return {"ic20": item["ic20"][0], "coverage": item["coverage"], "dates": item["dates"]}

    full = metrics(execute(repo, root, days, command))
    eligible = metrics(execute(repo, root, days, command, "--panel-dir", str(root / "eligible")))
    if eligible["coverage"] != 100 or not math.isclose(eligible["ic20"], -1):
        raise ValueError("Default minimum/reference population changed")
    alternate = root / "alternate"
    app_dir = alternate / "data"
    app_dir.mkdir(parents=True)
    with sqlite3.connect(database) as source, sqlite3.connect(app_dir / "market.db") as mirror:
        source.backup(mirror)
        mirror.execute("UPDATE kline_daily SET close=200-close")
    # Keep the panel path fixed. Confirm the layout helper resolves the
    # override to the actual alternate file before comparing command outputs.
    env = {k: v for k, v in os.environ.items() if not k.startswith("HARNESS_")}
    env.update(HARNESS_DATA_DIR=str(root), HARNESS_APP_DIR=str(app_dir), PYTHONDONTWRITEBYTECODE="1")
    helper = subprocess.check_output(
        [sys.executable, "-c", "from harness_layout import market_db; print(market_db())"],
        cwd=repo / "scripts", env=env, text=True).strip()
    if Path(helper) != app_dir / "market.db":
        raise ValueError("Layout control did not select the alternate market file")
    override = metrics(execute(repo, root, days, command, "--panel-dir", str(panel), app_dir=app_dir))
    alternate_only = metrics(execute(repo, alternate, days, command, "--panel-dir", str(panel)))
    if not math.isclose(full["ic20"], -alternate_only["ic20"]):
        raise ValueError("Opposite-return database control failed")
    return {"default_minimum": {"all_rows": full, "eligible_only": eligible},
            "same_panel_database_choice": {"data_root": full["ic20"], "app_override": override["ic20"],
                                          "alternate_as_data_root": alternate_only["ic20"]}}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    repo = parser.parse_args().repo.resolve()
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        results = observe(repo, root / "original")
        days = sessions()
        results["order_with_same_two_holdings"] = order_control(repo, root / "order", days)
        results.update(default_threshold_and_layout(repo, root / "threshold", days))
        print(json.dumps(results, indent=2))


if __name__ == "__main__":
    main()
