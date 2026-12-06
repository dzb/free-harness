"""Run the B1–B4 and B6 audit fixtures with Python 3 and a JDK 21+ (no downloads).

A successful run prints observations. A bad source path, compile error, or broken
control raises an error. The program operates entirely in a temporary directory.
"""

import argparse
import os
from pathlib import Path
import subprocess
import tempfile
from textwrap import dedent


# Replace infrastructure at the boundaries. All pricing, trade accounting,
# risk, performance and record serialization classes come from the checkout.
STUBS = {
    "org.slf4j.Logger": """
        public interface Logger {
            default void info(String format, Object... args) {}
            default void debug(String format, Object... args) {}
            default void warn(String format, Object... args) {}
        }
    """,
    "org.slf4j.LoggerFactory": """
        public class LoggerFactory {
            public static Logger getLogger(Class<?> type) { return new Logger() {}; }
        }
    """,
    "com.jujin.harness.backtest.report.BacktestLog": """
        public class BacktestLog {
            public static void init(Object... args) {}
            public static void start(Object... args) {}
            public static void end(Object... args) {}
        }
    """,
    "com.jujin.harness.market.TradingCalendar": """
        import java.time.LocalDate;
        public class TradingCalendar {
            public static boolean isTradingDay(LocalDate date, Market market) {
                return date.getDayOfWeek().getValue() <= 5;
            }
        }
    """,
    "com.jujin.freeway.ioc.annotation.Inject": "public @interface Inject {}",
    # The benchmark fixture uses the production market adapter. Its stock,
    # sector and index persistence dependencies are replaced at their API boundary.
    "com.jujin.harness.market.store.KLineStore": """
        import com.jujin.harness.market.*;
        import com.jujin.harness.market.service.FactorCoverage;
        import java.util.*;
        import java.time.LocalDate;
        public class KLineStore {
            public enum Period { DAILY }
            public static final String ADJUST_NONE = "NONE", ADJUST_QFQ = "QFQ";
            public static class FactorCoverageException extends RuntimeException {}
            public Optional<LocalDate> factorCoverageStart() { return Optional.empty(); }
            public FactorCoverage factorCoverage(LocalDate d, int days) { return FactorCoverage.UNKNOWN; }
            public List<KLineBar> query(String code, Market market, Period period,
                    LocalDate from, LocalDate to, String... adjust) { return List.of(); }
        }
    """,
    "com.jujin.harness.market.store.IndexKLineStore": """
        import com.jujin.harness.market.KLineBar;
        import java.util.*;
        import java.time.LocalDate;
        public class IndexKLineStore {
            public final List<KLineBar> rows = new ArrayList<>();
            public int reads;
            public List<KLineBar> query(String code, LocalDate from, LocalDate to) {
                reads++;
                return rows.stream().filter(b -> !b.date().isBefore(from) && !b.date().isAfter(to))
                    .sorted(Comparator.comparing(KLineBar::date)).toList();
            }
        }
    """,
    "com.jujin.harness.market.service.StockInfoIndex": """
        public class StockInfoIndex {
            public java.util.List<String> allCnCodes() { return java.util.List.of(); }
        }
    """,
    "com.jujin.harness.strategy.SectorHeatService": """
        import java.util.*;
        public class SectorHeatService {
            public Map<String, Object> getHeatMapAsOf(java.time.LocalDate d) { return Map.of(); }
            public List<String> getConceptTags(String code) { return List.of(); }
        }
    """,
    "com.jujin.freeway.ioc.event.EventBus": """
        import java.util.*;
        import java.util.function.Consumer;
        public class EventBus {
            private final Map<Class<?>, List<Consumer<Object>>> listeners = new HashMap<>();

            public <T> void subscribeEvent(Class<T> event, Consumer<T> callback) {
                listeners.computeIfAbsent(event, k -> new ArrayList<>())
                    .add(value -> callback.accept(event.cast(value)));
            }

            public void publishEvent(Object value) {
                for (var callback : listeners.getOrDefault(value.getClass(), List.of())) {
                    callback.accept(value);
                }
            }
        }
    """,
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, type=Path, help="free-harness checkout")
    repo = parser.parse_args().repo.resolve()
    modules = [repo / name / "src/main/java"
               for name in ("free-harness-backtest", "free-harness-market", "free-harness-strategy")]
    if not all(path.is_dir() for path in modules):
        parser.error(f"missing backtest, market or strategy module under {repo}")

    fixture = Path(__file__).with_name("EngineReplay.java").resolve()
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        for full_name, body in STUBS.items():
            file = work.joinpath(*full_name.split(".")).with_suffix(".java")
            file.parent.mkdir(parents=True, exist_ok=True)
            package = full_name.rpartition(".")[0]
            file.write_text(f"package {package};\n" + dedent(body).strip() + "\n",
                            encoding="utf-8")
        source_path = os.pathsep.join(map(str, [work, *modules]))
        subprocess.run(["java", "-m", "jdk.compiler/com.sun.tools.javac.Main",
                        "-encoding", "UTF-8", "--source-path", source_path,
                        "-d", str(work), str(fixture), str(fixture.with_name("BenchmarkReplay.java"))], check=True)
        subprocess.run(["java", "-cp", str(work), "EngineReplay"], check=True)
        subprocess.run(["java", "-cp", str(work), "BenchmarkReplay"], check=True)


if __name__ == "__main__":
    main()
