#!/usr/bin/env python3
"""Measure factor profiles from a free-harness checkout. Requires Python 3.9+ and JDK 21+.

Example (from the repository root): python3 path/to/factor_profiles.py --repo .
The output describes synthetic fixtures. Exit zero means the measurement completed.
"""
import argparse
import subprocess
import tempfile
from pathlib import Path


def sources(repo):
    package = Path("src/main/java/com/jujin/harness")
    strategy = repo / "free-harness-strategy" / package / "strategy"
    market = repo / "free-harness-market" / package / "market"
    return [
        strategy / "Factor.java",
        strategy / "StockFactors.java",
        strategy / "StockScore.java",
        strategy / "ScoringProfile.java",
        strategy / "IndustryScoreNormalizer.java",
        strategy / "GateRules.java",
        strategy / "ScoreUtils.java",
        strategy / "policy/FactorParams.java",
        market / "KLineBar.java",
        market / "CalibrationSettings.java",
    ]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", type=Path, default=Path.cwd(), help="free-harness checkout")
    args = parser.parse_args()
    # These two imports are used only in comments. Removing the imports in temporary
    # copies keeps the whole application and its database out of this calculation.
    unused_imports = {
        "import com.jujin.harness.strategy.adapter.ScoringSignalProvider;",
        "import com.jujin.harness.market.store.KLineStore;",
    }
    probe = Path(__file__).resolve().with_name("FactorProfileAudit.java")
    with tempfile.TemporaryDirectory() as directory:
        build = Path(directory)
        inputs = [probe]
        # The class gate reads only StockFactors. The financial-quality gate fixture
        # has zero filings and exits before JSON parsing. Fail if either starts
        # parsing, so these fixtures never manufacture financial data.
        json_package = "package com.jujin.freeway.commons.json;\n"
        json_types = {
            "JsonUtils": "public static JsonObject parseObject(String line) { throw new AssertionError(); }",
            "JsonObject": ("public Object get(String key) { throw new AssertionError(); } "
                           "public String getString(String key) { throw new AssertionError(); }"),
        }
        for name, methods in json_types.items():
            unit = build / (name + ".java")
            unit.write_text(json_package + f"public class {name} {{ {methods} }}", encoding="utf-8")
            inputs.append(unit)
        for source in sources(args.repo.resolve()):
            lines = source.read_text(encoding="utf-8").splitlines()
            unit = build / source.name
            unit.write_text(
                "\n".join(line for line in lines if line.strip() not in unused_imports) + "\n",
                encoding="utf-8",
            )
            inputs.append(unit)
        subprocess.run(
            ["java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
             "-encoding", "UTF-8", "-d", str(build), *map(str, inputs)],
            check=True,
        )
        subprocess.run(["java", "-cp", str(build), "FactorProfileAudit"], check=True)


if __name__ == "__main__":
    main()
