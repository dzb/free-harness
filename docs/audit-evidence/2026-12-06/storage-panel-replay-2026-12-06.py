#!/usr/bin/env python3
"""Compare per-stock PIT history with production preload SQL + Java historyLines.

Run from repo root with Python 3.9+ and a JDK 21+. No application dependencies.
A source refactor this small adapter cannot execute is INCONCLUSIVE (exit 2).
The optional --simulate-version-preload is a counterfactual control; it substitutes
only the preload SQL, not production filtering, and does not edit the checkout.
"""
import argparse
import calendar
from contextlib import closing
from datetime import date, timedelta
import json
from pathlib import Path
import re
import runpy
import sqlite3
import subprocess
import sys
import tempfile


EVIDENCE = Path("docs/audit-evidence/2026-12-06/storage-replay-2026-12-06.py")
PIPELINE = Path("free-harness-strategy/src/main/java/com/jujin/harness/strategy/BatchFactorPipeline.java")
JAVA_MAIN = """
    public static void main(String[] args) {
        var rows = new ArrayList<FinDataEntity>();
        for (int i = 1; i < args.length; i++) {
            String[] row = args[i].split(",");
            rows.add(new FinDataEntity("000001", LocalDate.parse(row[0]), LocalDate.parse(row[1]),
                null, null, null, new BigDecimal(row[2]), null, null, null, null,
                null, null, null, null, null, null));
        }
        historyLines(rows, LocalDate.parse(args[0]), 90).forEach(System.out::println);
    }
"""


def method(source, name):
    match = re.search(r"^    (?:private|public) static [^\n]*?\b" + name
                      + r"\([^\n]+?\) \{.*?^    \}", source, re.M | re.S)
    if not match:
        raise ValueError(f"Could not locate Java method {name}")
    return match.group()


def compile_panel(directory, store_file, pipeline_file):
    store = store_file.read_text(encoding="utf-8")
    pipeline = pipeline_file.read_text(encoding="utf-8")
    adapter = directory / "Panel.java"
    adapter.write_text("import java.util.*; import java.time.*; import java.math.*;\n"
                       "import com.jujin.harness.market.store.FinDataEntity;\n"
                       "class FundamentalsStore {\n" + method(store, "formatAsJsonl")
                       + "\n" + method(store, "append") + "\n}\n"
                       "class Panel {\n" + method(pipeline, "historyLines") + JAVA_MAIN + "}\n",
                       encoding="utf-8")
    subprocess.run(["java", "-m", "jdk.compiler/com.sun.tools.javac.Main", "-d", str(directory),
                    str(adapter), str(store_file.with_name("FinDataEntity.java"))], check=True)


def replay(repo, simulate):
    base = runpy.run_path(str(repo / EVIDENCE))
    store_file = repo / base["STORE_PATH"]
    store = store_file.read_text(encoding="utf-8")

    def sql(name):
        return base["sql_constant"](store, name)

    preload = base["preload_query"](store)
    if simulate:
        preload = "SELECT * FROM fin_data_versions ORDER BY code, report_date DESC, visible_date DESC"
    history = sql("HISTORY_SQL")
    writes = [sql("MERGE_SQL"), sql("VERSION_SQL")]
    with tempfile.TemporaryDirectory() as tmp, closing(sqlite3.connect(":memory:")) as db:
        directory = Path(tmp)
        compile_panel(directory, store_file, repo / PIPELINE)
        db.row_factory = sqlite3.Row
        for name in ("DDL", "VERSIONS_DDL"):
            db.execute(sql(name))

        def write(report, publication, eps):
            values = {"code": "000001", "report_date": str(report), "publish_date": str(publication),
                      "visible_date": str(publication), "eps": eps}
            with db:
                for statement in writes:
                    db.execute(statement, {k: values.get(k) for k in re.findall(r":(\w+)", statement)})

        def compare(day):
            cutoff = date.fromisoformat(day) - timedelta(days=90)
            params = {"code": "000001", "as_of": day, "cutoff": str(cutoff), "limit": 16}
            direct = [(r["report_date"], r["publish_date"], r["eps"]) for r in db.execute(history, params)]
            inputs = [f'{r["report_date"]},{r["publish_date"]},{r["eps"]}' for r in db.execute(preload)]
            result = subprocess.run(["java", "-cp", str(directory), "Panel", day, *inputs],
                                    text=True, capture_output=True, check=True)
            panel = [(r["reportDate"], r["publishDate"], r["eps"])
                     for r in map(json.loads, result.stdout.splitlines())]
            return direct, panel

        # 15 original quarters followed by Q1 2024 with an April release and an August correction.
        originals = []
        for i in range(16):
            year, quarter = divmod(2024 * 4 - 15 + i, 4)
            month = 3 * (quarter + 1)
            report = date(year, month, calendar.monthrange(year, month)[1])
            publication = report + timedelta(days=20)
            write(report, publication, i + 1)
            originals.append((str(report), str(publication), i + 1))
        originals.reverse()
        control, panel = compare("2024-05-01")
        if control != originals or panel != originals:
            raise ValueError("Unrevised 16-quarter control failed")
        write(date(2024, 3, 31), date(2024, 8, 20), 99)
        passed = True
        for day, expected_eps in (("2024-05-01", 16), ("2024-09-01", 99)):
            direct, panel = compare(day)
            # Check each path against an independent expected list, including all older 15 quarters.
            publication = "2024-04-20" if expected_eps == 16 else "2024-08-20"
            expected = [("2024-03-31", publication, expected_eps), *originals[1:]]
            on_oldest = originals[-1][0]
            print(f"{day} direct={len(direct)}, panel={len(panel)}, "
                  f"distinct panel quarters={len(set(r[0] for r in panel))}, "
                  f"Q1 panel EPS={[r[2] for r in panel if r[0] == '2024-03-31']}, "
                  f"oldest expected quarter ({on_oldest}) present={any(r[0] == on_oldest for r in panel)}")
            passed = passed and direct == expected and panel == expected
        return passed


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd())
    parser.add_argument("--simulate-version-preload", action="store_true")
    args = parser.parse_args()
    try:
        passed = replay(args.repo.resolve(), args.simulate_version_preload)
    except (OSError, ValueError, KeyError, IndexError, sqlite3.Error, subprocess.SubprocessError) as exc:
        print(f"INCONCLUSIVE: {exc}", file=sys.stderr)
        sys.exit(2)
    print("PASS" if passed else "MISMATCH")
    sys.exit(0 if passed else 1)
