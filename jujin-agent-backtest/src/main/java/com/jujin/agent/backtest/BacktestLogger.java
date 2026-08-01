package com.jujin.agent.backtest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Dedicated backtest trading log — rotates to ~/.freeway-agent/logs/backtest-{strategy}-{date}.log.
 * Captures every position open/close, order execution, and daily portfolio state.
 */
public final class BacktestLogger {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestLogger.class);
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Path LOG_FILE = Path.of(System.getProperty("user.home"),
        ".freeway-agent", "logs", "backtest.log");

    private static Path currentFile = LOG_FILE;
    private static String strategyId = "unknown";

    private BacktestLogger() {}

    /** Rotate: backtest-{strategy}-{date}.log for each run. */
    public static synchronized void init(String strategy, LocalDate startDate) {
        strategyId = strategy;
        currentFile = Path.of(System.getProperty("user.home"),
            ".freeway-agent", "logs",
            "backtest-" + strategy + "-" + startDate + ".log");
        try { Files.createDirectories(currentFile.getParent()); }
        catch (IOException e) { LOG.warn("Cannot create backtest log dir: {}", e.getMessage()); }
    }

    private static synchronized void write(String level, String message) {
        String ts = java.time.LocalDateTime.now().format(TS_FMT);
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

    public static void tradeOpen(LocalDate date, String code, String name, double price,
                                  double pct, String reason) {
        write("TRADE", String.format("%s OPEN  %s %s @%.2f %.1f%% %s", date, code, name, price, pct * 100, reason));
    }

    public static void tradeClose(LocalDate date, String code, String name, double price,
                                   double cost, double returnPct, String reason) {
        write("TRADE", String.format("%s CLOSE %s %s @%.2f cost=%.2f ret=%.2f%% %s",
            date, code, name, price, cost, returnPct * 100, reason));
    }

    public static void tradeAdd(LocalDate date, String code, String name, double price,
                                 double pct, String reason) {
        write("TRADE", String.format("%s ADD   %s %s @%.2f +%.1f%% %s", date, code, name, price, pct * 100, reason));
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
