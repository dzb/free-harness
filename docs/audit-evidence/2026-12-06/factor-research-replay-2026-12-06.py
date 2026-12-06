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


def build_inputs(root, days):
    data = root / "data"
    data.mkdir()
    codes = [f"{i:06d}" for i in range(1, 41)]
    rows = []
    database = data / "market.db"
    with sqlite3.connect(database) as db:
        db.executescript("""
            CREATE TABLE kline_daily(market, code, trade_date, open, close);
            CREATE TABLE factor_daily(market, code, trade_date, factor);
            CREATE TABLE kline_index(code, trade_date, open, close);
        """)
        for i, code in enumerate(codes):
            group, within = divmod(i, 20)
            label = 20 * group + 20 - within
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


def execute(repo, root, days, name, *args):
    output = root / f"{name}-output.json"
    output.unlink(missing_ok=True)
    env = {k: v for k, v in os.environ.items()
           if not k.startswith("HARNESS_")}
    env.update(HARNESS_DATA_DIR=str(root), PYTHONDONTWRITEBYTECODE="1")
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    repo = parser.parse_args().repo.resolve()
    with tempfile.TemporaryDirectory() as directory:
        print(json.dumps(observe(repo, Path(directory)), indent=2))


if __name__ == "__main__":
    main()
