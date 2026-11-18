package com.jujin.harness.backtest.report;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.format.DateTimeFormatter;
import java.time.LocalDate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Dedicated backtest trading log — rotates to {DataLayout.logsDir()}/backtest-{strategy}-{date}.log.
 * Captures every position open/close, order execution, and daily portfolio state.
 */
public final class BacktestLog {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestLog.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Path logDir() {
        return com.jujin.harness.market.DataLayout.logsDir();
    }

    private static Path currentFile = logDir().resolve("backtest.log");
    private static String strategyId = "unknown";

    private BacktestLog() {}

    /** Rotate: backtest-{strategy}-{date}.log for each run. */
    public static synchronized void init(String strategy, LocalDate startDate) {
        strategyId = strategy;
        currentFile = logDir().resolve("backtest-" + strategy + "-" + startDate + ".log");
        try { Files.createDirectories(currentFile.getParent()); }
        catch (IOException e) { LOG.warn("Cannot create backtest log dir: {}", e.getMessage()); }
    }

    private static synchronized void write(String level, String message) {
        String ts = com.jujin.harness.market.TimeUtils.nowCnDateTime().format(TS_FMT);
        String line = String.format("%s [%s] [%s] %s%n", ts, level, strategyId, message);
        try {
            Files.writeString(currentFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) { LOG.warn("Failed to write backtest log: {}", e.getMessage()); }
    }

    // ── public API ──────────────────────────────────────────

    public static void start(String strategy, LocalDate start, LocalDate end, double capital) {
        write("INFO", String.format("═══ BACKTEST START ═══ strategy=%s %s→%s capital=%.0f", strategy, start, end, capital));
    }

    public static void end(String strategy, double totalReturn, double sharpe, double maxDD, int trades) {
        write("INFO", String.format("═══ BACKTEST END ═══ return=%.2f%% sharpe=%.2f maxDD=%.2f%% trades=%d",
            totalReturn * 100, sharpe, maxDD * 100, trades));
    }




    public static void order(LocalDate date, String code, String action, double price,
                              int shares, String reason) {
        write("ORDER", String.format("%s %-5s %s @%.2f ×%d %s", date, action, code, price, shares, reason));
    }

    public static void daily(LocalDate date, double nav, double benchmark, int positions, double cash) {
        write("DAILY", String.format("%s NAV=%.2f BM=%.2f pos=%d cash=%.0f", date, nav, benchmark, positions, cash));
    }

    public static void info(String msg) { write("INFO", msg); }
    public static void warn(String msg) { write("WARN", msg); }
}
