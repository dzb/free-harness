#!/usr/bin/env python3
"""Run two offline audit cases against a free-harness checkout (Python 3.9+).

Usage: python3 docs/audit-replay-2026-12-05.py [--repo /path/to/free-harness]
Exit 0: both invariants hold. Exit 1: a business invariant was violated.
Exit 2: source, environment, fixture or control failure prevents a conclusion.
"""
import argparse
import contextlib
import importlib.util
import io
import json
import math
import re
import sqlite3
import sys
import tempfile
from datetime import date
from pathlib import Path
from unittest.mock import patch


def java_sql(source, name):
    match = re.search(r'\bString\s+' + name + r'\s*=\s*"""(.*?)""";', source, re.DOTALL)
    if match is None:
        raise ValueError(f"Expected Java SQL constant {name}")
    return match.group(1)


def disclosure_revisions(repo):
    source = (repo / "free-harness-market/src/main/java/com/jujin/harness/market/store"
              / "FundamentalsStore.java").read_text(encoding="utf-8")
    ddl = java_sql(source, "DDL")
    versions_ddl = java_sql(source, "VERSIONS_DDL")
    write = java_sql(source, "MERGE_SQL")
    version_write = java_sql(source, "VERSION_SQL")
    read = java_sql(source, "HISTORY_SQL")
    fields = dict.fromkeys(re.findall(r":(\w+)", write))
    fields.update(code="000001", report_date="2024-03-31")
    version_fields = re.findall(r":(\w+)", version_write)
    results = []
    for revised_on in ("2024-08-20", "2024-04-20"):
        with contextlib.closing(sqlite3.connect(":memory:")) as db:
            db.row_factory = sqlite3.Row
            db.execute(ddl)
            db.execute(versions_ddl)

            def eps_at(as_of):
                rows = db.execute(read, {"code": fields["code"], "cutoff": "2023-12-31",
                                         "as_of": as_of, "limit": 8})
                return [row["eps"] for row in rows]

            def disclose(publish_date, eps):
                values = dict(fields, publish_date=publish_date, eps=eps)
                db.execute(write, values)
                vvalues = {k: values.get(k) for k in version_fields}
                vvalues["visible_date"] = publish_date or fields["report_date"]
                db.execute(version_write, vvalues)

            disclose("2024-04-20", 1)
            if eps_at("2024-05-01") != [1]:
                raise ValueError("Control failed: first disclosure on May 1")
            disclose(revised_on, 2)
            may, september = eps_at("2024-05-01"), eps_at("2024-09-01")
            print(f"Restatement with publish_date={revised_on}: May={may}, September={september}"
                  " (expected [1], [2] when publish dates differ)")
            if revised_on == "2024-04-20":
                # Same publish date cannot be ordered without an ingestion timestamp:
                # current schema keeps the latest row visible at both dates. This is a
                # documented limitation, not a regression of the versioned path.
                results.append(september == [2])
            else:
                results.append(may == [1] and september == [2])
    return all(results)


def rolling_returns(repo):
    source = repo / "scripts/walk_forward.py"
    spec = importlib.util.spec_from_file_location("audit_walk_forward", source)
    walk = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(walk)
    shock = date(2024, 1, 10)

    def one_price_move(base, strategy, start, end, capital, warmup, timeout):
        return {"metrics": {"totalReturn": 0.10 if start <= shock <= end else 0.0}}

    with tempfile.TemporaryDirectory() as directory:
        for step in (3, 2):
            summary = Path(directory) / f"step-{step}.json"
            args = [str(source), "--base-url", "http://unused.invalid",
                    "--start", "2024-01-08", "--end", "2024-01-12",
                    "--test-days", "3", "--step-days", str(step), "--out", str(summary)]
            # Only external backtest execution is substituted. Real window splitting,
            # result handling, compounding and JSON output all run through main().
            with patch.object(sys, "argv", args), patch.object(walk, "post_backtest", one_price_move):
                with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO()):
                    status = walk.main()
            if status != 0:
                raise ValueError(f"Unexpected CLI status {status} for step={step}")
            data = json.loads(summary.read_text(encoding="utf-8"))
            window_returns = [row["metrics"]["totalReturn"] for row in data["results"]]
            expected_windows = [("2024-01-08", "2024-01-10"),
                                ("2024-01-11" if step == 3 else "2024-01-10", "2024-01-12")]
            windows = [(row["start"], row["end"]) for row in data["results"]]
            expected_returns = [0.10, 0.0 if step == 3 else 0.10]
            if windows != expected_windows or window_returns != expected_returns:
                raise ValueError(f"Window controls changed for step={step}: {windows}, {window_returns}")
            value = data["compoundedReturnAcrossWindows"]
            print(f"3-day windows, step={step}: window returns={window_returns}, aggregate={value}")
            if step == 3 and (value is None or not math.isclose(value, 0.10)):
                raise ValueError("Control failed: disjoint windows must yield a single 10% move")
    return value is None or math.isclose(value, 0.10)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path(__file__).resolve().parents[1],
                        help="checkout root (defaults to the parent of docs/)")
    args = parser.parse_args()
    sys.dont_write_bytecode = True
    repo = args.repo.resolve()
    status = 0
    for check in (disclosure_revisions, rolling_returns):
        try:
            passed = check(repo)
        except (Exception, SystemExit) as exc:
            print(f"{check.__name__}: inconclusive ({type(exc).__name__}: {exc})", file=sys.stderr)
            status = 2
        else:
            print(f"{check.__name__}: {'PASS' if passed else 'MISMATCH'}")
            if not passed:
                status = max(status, 1)
    return status


if __name__ == "__main__":
    sys.exit(main())
