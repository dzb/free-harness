#!/usr/bin/env python3
"""Replay S2 coverage SQL and S4 FTS5 search SQL with Python 3.9+.

From the repository root run this file; --repo PATH selects another checkout.
Exit 0: all selected invariants hold. 1: mismatch. 2: adapter or control unavailable.
S4 models the current (code,date) merge on the two actual SQL result sets.
It does not start HTTP handlers, the Java ORM, or rebuild the JSONL index.
"""
import argparse
from contextlib import closing
import json
from pathlib import Path
import re
import sqlite3
import sys

MARKET = Path("free-harness-market/src/main/java/com/jujin/harness/market/store")
SEARCH = Path("free-harness-diagnosis/src/main/java/com/jujin/harness/diagnosis/store/DiagnosisSearchIndex.java")
TOKEN = r'"(?:\\.|[^"\\])*"|[\w.]+'


def sql(source, anchor, terminator, names=None):
    """Read one literal Java SQL expression, allowing only named table references and '+'."""
    if anchor not in source:
        raise ValueError(f"Missing Java source anchor {anchor!r}")
    fragment = source.split(anchor, 1)[1]
    if terminator not in fragment:
        raise ValueError(f"Missing expression terminator after {anchor!r}")
    expression = fragment.split(terminator, 1)[0].strip()
    if not re.fullmatch(rf"(?:{TOKEN})(?:\s*\+\s*(?:{TOKEN}))*", expression):
        raise ValueError(f"Unsupported SQL expression after {anchor!r}")
    return "".join(json.loads(t) if t.startswith('"') else (names or {})[t]
                   for t in re.findall(TOKEN, expression))


def coverage(repo, db):
    price = (repo / MARKET / "KLineStore.java").read_text(encoding="utf-8")
    factor = (repo / MARKET / "AdjustmentFactorStore.java").read_text(encoding="utf-8")
    names = {n: sql(price, f"String {n} = ", ";") for n in ("TABLE_COVERAGE", "TABLE_DAILY")}
    names["TABLE"] = sql(factor, "String TABLE = ", ";")
    names["KLineStore.TABLE_COVERAGE"] = names["TABLE_COVERAGE"]
    names["period.table"] = names["TABLE_DAILY"]
    for source, name in ((price, "COVERAGE_DDL"), (price, "DDL"), (factor, "DDL")):
        db.execute(sql(source, f"String {name} =", ";", names))
    refresh = price.split("private void refreshCoverageLocked(", 1)[1]
    delete = sql(refresh, 'db.execute(', ',\n', names)
    insert = sql(refresh.split('db.execute(', 1)[1], 'db.execute(', ',\n', names)
    upsert = sql(factor, "var sql = ", ";", names)
    meta = factor.split("private void updateFactorCoverage(", 1)[1]
    bounds = sql(meta, "db.query(", ", market.name()", names)
    update = sql(meta, "db.execute(", ",\n", names)
    key = {"m": "CN", "c": "X", "p": "DAILY", "a": "NONE"}

    def write_price(day):
        db.execute("INSERT INTO kline_daily(market, code, trade_date, adjust) VALUES ('CN','X',?,'NONE')", (day,))
        db.execute(delete, key)
        db.execute(insert, key)

    def write_factor(value):
        db.execute(upsert, ("CN", "X", "2024-01-03", value))
        first, last = db.execute(bounds, key).fetchone()
        return db.execute(update, dict(key, a=first, b=last)).rowcount

    def state():
        row = db.execute("SELECT factor_first_date, factor_last_date, factor_version FROM data_coverage").fetchone()
        return tuple(row) if row is not None else (None, None, None)

    affected = write_factor(0.7)
    write_price("2024-01-03")
    factor_first = state()
    print(f"S2 factor before price: coverage UPDATE affected {affected}; after first price: {factor_first}")
    write_factor(0.8)
    original = state()
    write_price("2024-01-04")
    refreshed = state()
    fact = db.execute("SELECT factor FROM factor_daily").fetchone()[0]
    write_factor(1.2)
    corrected = state()
    if fact != 0.8 or db.execute("SELECT factor FROM factor_daily").fetchone()[0] != 1.2:
        raise ValueError("Factor fact-table control failed")
    print(f"S2 factor=0.8: {original}; after next price: {refreshed}; factor=1.2: {corrected}")
    expected = ("2024-01-03", "2024-01-03")
    return (all(s[:2] == expected for s in (factor_first, original, refreshed, corrected))
            and isinstance(original[2], int) and isinstance(corrected[2], int)
            and refreshed[2] == original[2] and corrected[2] > original[2])


def search(repo, db):
    source = (repo / SEARCH).read_text(encoding="utf-8")
    create = sql(source.split("private void ensureTable()", 1)[1], "db.execute(", ");")
    insert = sql(source.split("public void index(", 1)[1], "db.execute(", ",\n")
    body = source.split("public List<Map<String, Object>> search(", 1)[1].split("return merged.values()", 1)[0]
    if body.count('r.asString("code") + "|" + r.asString("date")') != 2:
        raise ValueError("Search merge contract changed; re-evaluate the per-code/day oracle")
    match = sql(body, "db.query(", ", escapePhrase(")
    like = sql(body.split("String like = ", 1)[1], "db.query(", ", like, like, like)")
    db.execute(create)

    def compare(term, in_body, limit):
        db.execute("DELETE FROM diagnosis_fts")
        for code, day, decision in (("X", "2024-05-02", "BUY"), ("X", "2024-05-02", "SELL"),
                                    ("Y", "2024-05-01", "HOLD")):
            db.execute(insert, (code, code, day, decision, term, term if in_body else "ordinary text"))
        m = list(db.execute(match, (f'"{term}"', limit)))
        l = list(db.execute(like, [f"%{term}%"] * 3))
        keys = list(dict.fromkeys((r["code"], r["date"]) for r in m + l))[:limit]
        print(f"S4 {term}, limit={limit}: MATCH={[r['code'] for r in m]}, "
              f"LIKE={[r['code'] for r in l]}, merged keys={keys}")
        return keys

    keys = [("X", "2024-05-02"), ("Y", "2024-05-01")]
    style_only = compare("STYLEONLY", False, 2)
    if compare("STYLEONLY", False, 3) != keys or compare("BODYALSO", True, 2) != keys:
        raise ValueError("FTS style or content control failed")
    return style_only == keys


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--case", choices=["S2", "S4", "all"], default="all")
    args = parser.parse_args()
    try:
        checks = []
        for case, run in (("S2", coverage), ("S4", search)):
            if args.case in ("all", case):
                with closing(sqlite3.connect(":memory:")) as conn:
                    conn.row_factory = sqlite3.Row
                    checks.append(run(args.repo, conn))
    except (OSError, ValueError, KeyError, IndexError, sqlite3.Error) as exc:
        print(f"INCONCLUSIVE: {exc}", file=sys.stderr)
        sys.exit(2)
    print("PASS" if all(checks) else "MISMATCH")
    sys.exit(0 if all(checks) else 1)
