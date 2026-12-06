"""Run the B1–B3 audit fixtures with Python 3 and a JDK 21+ (no downloads).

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
    # MarketDataAccess imports this type. Quotes are injected by the fixture.
    "com.jujin.harness.market.store.KLineStore": "public class KLineStore {}",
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
               for name in ("free-harness-backtest", "free-harness-market")]
    if not all(path.is_dir() for path in modules):
        parser.error(f"missing backtest or market module under {repo}")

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
                        "-d", str(work), str(fixture)], check=True)
        subprocess.run(["java", "-cp", str(work), "EngineReplay"], check=True)


if __name__ == "__main__":
    main()
