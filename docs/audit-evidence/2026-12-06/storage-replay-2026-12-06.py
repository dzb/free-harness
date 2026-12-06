#!/usr/bin/env python3
"""Replay the S1 financial-disclosure SQL case offline with Python 3.9+.

From the repository root run: python3 docs/audit-evidence/2026-12-06/storage-replay-2026-12-06.py
Use --repo PATH for a different checkout. Exit 0 means both SQL read paths
retain the versions required by the fixture, 1 means an invariant failed,
and 2 means the fixture, source layout or SQL could not be evaluated.

This checks the inputs returned by the batch preloader. The audit separately
exercised the production Java historyLines filter. No Java or network needed.
"""

import argparse
import re
import sqlite3
import sys
from contextlib import closing
from pathlib import Path


STORE_PATH = Path(
    "free-harness-market/src/main/java/com/jujin/harness/market/store/FundamentalsStore.java"
)


def sql_constant(source, name):
    pattern = rf'\bString\s+{name}\s*=\s*"""(.*?)""";'
    match = re.search(pattern, source, re.DOTALL)
    if match is None:
        raise ValueError(f"Cannot locate SQL constant {name}")
    return match.group(1)


def preload_query(source):
    method = re.search(r"\bloadAllRows\(\)\s*\{(.*?)\n    \}", source, re.DOTALL)
    if method is None:
        raise ValueError("Cannot locate loadAllRows()")
    query = re.search(r'db\.query\("([^"\n]+)"\)', method.group(1))
    if query is None:
        raise ValueError("Cannot extract a SQL literal from loadAllRows()")
    return query.group(1)


def write_disclosure(db, statements, publication, eps):
    values = {
        "code": "000001",
        "report_date": "2024-03-31",
        "publish_date": publication,
        "visible_date": publication,
        "eps": eps,
    }
    with db:
        for sql in statements:
            fields = re.findall(r":(\w+)", sql)
            db.execute(sql, {key: values.get(key) for key in fields})


def replay(repo):
    source = (repo / STORE_PATH).read_text(encoding="utf-8")
    write = [sql_constant(source, name) for name in ("MERGE_SQL", "VERSION_SQL")]
    history = sql_constant(source, "HISTORY_SQL")
    preload = preload_query(source)
    with closing(sqlite3.connect(":memory:")) as db:
        db.row_factory = sqlite3.Row
        for name in ("DDL", "VERSIONS_DDL"):
            db.execute(sql_constant(source, name))

        def history_eps(day):
            params = {"code": "000001", "as_of": day, "cutoff": "2023-12-31", "limit": 8}
            return [row["eps"] for row in db.execute(history, params)]

        def preload_versions():
            return [(row["publish_date"], row["eps"]) for row in db.execute(preload)]

        old, revised = ("2024-04-20", 1), ("2024-08-20", 2)
        write_disclosure(db, write, *old)
        if history_eps("2024-05-01") != [1] or preload_versions() != [old]:
            raise ValueError("Control failed before the revision")

        write_disclosure(db, write, *revised)
        may = history_eps("2024-05-01")
        september = history_eps("2024-09-01")
        versions = preload_versions()
        print(f"Per-stock history: May={may}, September={september}; expected [1], [2]")
        print(f"Batch preload (publication, EPS): {versions}; required {old} and {revised}")
        return may == [1] and september == [2] and old in versions and revised in versions


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    args = parser.parse_args()
    try:
        passed = replay(args.repo)
    except (OSError, ValueError, sqlite3.Error, IndexError) as exc:
        print(f"INCONCLUSIVE: {exc}", file=sys.stderr)
        return 2
    print("PASS" if passed else "MISMATCH")
    return 0 if passed else 1


if __name__ == "__main__":
    sys.exit(main())
