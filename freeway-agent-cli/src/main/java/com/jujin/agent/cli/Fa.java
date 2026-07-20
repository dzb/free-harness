package com.jujin.agent.cli;

import picocli.CommandLine;
import picocli.CommandLine.Command;

import java.io.PrintStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Command(name = "fa", version = "0.0.2",
         description = "Freeway Agent CLI — multi-market stock analysis",
         subcommands = {
             Fa.Diagnose.class, Fa.Quote.class, Fa.KLine.class,
             Fa.Indicator.class, Fa.Search.class, Fa.Watchlist.class,
             Fa.Portfolio.class, Fa.Overview.class, Fa.Screen.class, Fa.Backtest.class,
             Fa.Compare.class, Fa.Sentiment.class, Fa.Alerts.class,
             Fa.Collect.class, Fa.Pulse.class, Fa.Dag.class,
             Fa.DataFeed.class, Fa.Status.class, Fa.Metrics.class,
             Fa.Memory.class, Fa.History.class, Fa.ReRun.class,
             Fa.Sector.class, Fa.Trend.class, Fa.Report.class,
             Fa.Batch.class, Fa.Latest.class, Fa.HealthAll.class,
             Fa.AnalysisStats.class, Fa.Recent.class,
             Fa.Profile.class, Fa.Data.class,
             Fa.Calibrate.class, Fa.Weights.class,
             CommandLine.HelpCommand.class
         },
         mixinStandardHelpOptions = true)
public class Fa implements Runnable {

    @CommandLine.Option(names = {"-u", "--url"},
        description = "API base URL (env: FA_API_URL, default http://localhost:8080/api)")
    static String apiBase = System.getenv().getOrDefault("FA_API_URL", "http://localhost:8080/api");

    static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    static final String BOLD = "\033[1m", GREEN = "\033[32m", YELLOW = "\033[33m";
    static final String RED = "\033[31m", CYAN = "\033[36m", RESET = "\033[0m";

    // ── Market detection ──────────────────────────────────

    static String mkt(String code) {
        if (code.matches("^0\\d{4}$")) return "HK";
        if (code.matches("^[A-Za-z]{1,5}$")) return "US";
        return "CN";
    }
    static String qPath(String code) {
        return switch (mkt(code)) { case "US" -> "/us/quote/" + code; case "HK" -> "/hk/quote/" + code; default -> "/quote/" + code; };
    }
    static String kPath(String code, int bars) {
        return switch (mkt(code)) {
            case "US" -> "/us/kline/" + code + "?bars=" + bars;
            case "HK" -> "/hk/kline/" + code + "?range=6mo";
            default -> "/quote/" + code + "/kline?bars=" + bars;
        };
    }
    static String aPath(String code, String mode) {
        String m = switch (mkt(code)) {
            case "US" -> "/us/analysis/"; case "HK" -> "/hk/analysis/"; default -> "/analysis/";
        };
        return m + code + (mode != null ? "?mode=" + mode : "");
    }
    static String indPath(String code, String name, int bars) {
        return switch (mkt(code)) {
            case "US" -> "/us/indicator/" + code + "/" + name + "?bars=" + bars;
            case "HK" -> "/hk/indicator/" + code + "/" + name + "?bars=" + bars;
            default -> "/cn/indicator/" + code + "/" + name + "?bars=" + bars;
        };
    }

    // ═══════════════════════════════════════════════════════════
    // Commands
    // ═══════════════════════════════════════════════════════════

    @Command(name = "diag", aliases = "d", description = "诊断股票（同步）")
    static class Diagnose implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @Override public void run() {
            String json = get(aPath(code, mode));
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 诊股报告 ━━━" + RESET);
            println("股票:   " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
            println("日期:   " + attr(json, "date"));
            String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
            String color = dec.contains("SELL") || dec.contains("UNDERWEIGHT") ? RED
                : dec.contains("BUY") || dec.contains("OVERWEIGHT") ? GREEN : YELLOW;
            println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%\n");
            printWrapped(attr(json, "reasoning"), 80, "    ");
        }
    }

    @Command(name = "quote", aliases = "q", description = "实时行情（自动识别 CN/US/HK）")
    static class Quote implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get(qPath(code));
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            String name = attr(json, "name"), c = attr(json, "code"), m = attr(json, "market");
            println(GREEN + BOLD + "━━━ " + name + " (" + c + ") [" + m + "]" + RESET);
            println("现价:   " + attr(json, "curPrice") + "  昨收: " + attr(json, "lastClose"));
            println("最高:   " + attr(json, "high") + "  最低: " + attr(json, "low"));
            if (!attr(json, "pe").isEmpty()) println("PE:     " + attr(json, "pe") + "  PB: " + attr(json, "pb"));
            if (!attr(json, "peTtm").isEmpty()) println("PE(TTM): " + attr(json, "peTtm"));
            if (!attr(json, "marketCap").isEmpty()) println("市值:   " + fmtCap(attr(json, "marketCap")));
            if (!attr(json, "changePct").isEmpty()) println("涨跌:   " + attr(json, "changePct") + "%");
            if (!attr(json, "volume").isEmpty()) println("成交量: " + attr(json, "volume"));
            if (!attr(json, "high52w").isEmpty()) println("52周高: " + attr(json, "high52w") + "  52周低: " + attr(json, "low52w"));
        }
    }

    @Command(name = "kline", aliases = "k", description = "K 线数据")
    static class KLine implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "条数 (默认 30)")
        int bars = 30;
        @Override public void run() {
            String json = get(kPath(code, bars));
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " K线 (最近" + items.size() + "条) ━━━" + RESET);
            for (String item : items) {
                String d = attr(item, "date"), o = attr(item, "open"), h = attr(item, "high");
                String l = attr(item, "low"), c = attr(item, "close"), v = attr(item, "volume");
                String ch = !o.isEmpty() ? fmtChg(c, o) : "";
                println("  " + d + "  O:" + pad(o,8) + " H:" + pad(h,8) + " L:" + pad(l,8) + " C:" + pad(c,8) + ch + (!v.isEmpty() ? "  Vol:" + v : ""));
            }
        }
    }

    @Command(name = "indicator", aliases = "i", description = "技术指标")
    static class Indicator implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-n", "--name"}, description = "macd/rsi/kdj/boll/ma", required = true)
        String name;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "周期 (默认 120)")
        int bars = 120;
        @Override public void run() {
            String json = get(indPath(code, name, bars));
            if (json == null) return;
            var items = extractArray(json, "data");
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " " + name.toUpperCase() + " ━━━" + RESET);
            for (String item : items.subList(Math.max(0, items.size()-15), items.size())) {
                String d = attr(item, "date");
                String line = "  " + d;
                for (var entry : extractFields(item).entrySet())
                    if (!entry.getKey().equals("date"))
                        line += "  " + entry.getKey() + "=" + entry.getValue();
                println(line);
            }
        }
    }

    @Command(name = "search", aliases = "s", description = "搜索股票")
    static class Search implements Runnable {
        @CommandLine.Parameters(paramLabel = "QUERY") String query;
        @CommandLine.Option(names = {"-l", "--limit"}, description = "最大结果数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/search?q=" + encode(query) + "&limit=" + limit);
            if (json == null) return;
            var results = extractArray(json, "results");
            if (results.isEmpty()) { println(YELLOW + "无匹配结果" + RESET); return; }
            println(CYAN + BOLD + "━━━ 搜索结果: " + extractStr(json, "count") + " 条 ━━━" + RESET);
            for (String r : results)
                println("  " + extractStr(r, "code") + "  " + extractStr(r, "name") + "  [" + extractStr(r, "market") + "]");
        }
    }

    @Command(name = "watchlist", aliases = "w", description = "自选管理")
    static class Watchlist implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加代码（逗号分隔）")
        String add;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除代码")
        String remove;
        @Override public void run() {
            if (add != null) {
                get("/watchlist/" + market + "?stocks=" + add, "POST");
                println(GREEN + "已添加: " + add + " → " + market + RESET);
            } else if (remove != null) {
                String cur = get("/watchlist/" + market);
                var keep = new ArrayList<String>();
                for (String s : extractArrayStr(cur, "stocks").split(","))
                    if (!s.trim().equals(remove) && !s.trim().isEmpty()) keep.add(s.trim());
                get("/watchlist/" + market + "?stocks=" + encode(String.join(",", keep)), "POST");
                println(RED + "已删除: " + remove + RESET);
            } else {
                String json = get("/watchlist/" + market);
                if (json == null) return;
                String raw = extractArrayStr(json, "stocks");
                println(CYAN + BOLD + "━━━ " + market + " 自选 ━━━" + RESET);
                for (String s : raw.split(",")) println("  " + s.trim());
            }
        }
    }

    @Command(name = "portfolio", aliases = "pf", description = "虚拟持仓",
             subcommands = {Portfolio.Execute.class})
    static class Portfolio implements Runnable {
        @Override public void run() {
            String json = get("/portfolio");
            if (json == null) return;
            println(BOLD + "━━━ 虚拟持仓 ━━━" + RESET);
            println("现金:   " + extractStr(json, "cash"));
            println("收益:   " + extractStr(json, "pnl") + "  " + extractStr(json, "pnlPct"));
            String holdingsStr = extractArrayStr(json, "holdings");
            if (!holdingsStr.isEmpty()) {
                println(BOLD + "持仓:" + RESET);
                for (String h : holdingsStr.split("\\},\\{")) {
                    String c = between(h, "\"code\":\"", "\"");
                    String n = between(h, "\"name\":\"", "\"");
                    String s = between(h, "\"shares\":", ",");
                    if (!c.isEmpty()) println("  " + c + "  " + n + "  " + s + "股");
                }
            }
        }

        @Command(name = "execute", aliases = "x", description = "执行交易")
        static class Execute implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码", required = true)
            String code;
            @CommandLine.Option(names = {"-d", "--decision"}, description = "BUY/HOLD/SELL", required = true)
            String decision;
            @CommandLine.Option(names = {"--conf"}, description = "置信度 0-100")
            String confidence;
            @CommandLine.Option(names = {"--pos"}, description = "仓位百分比")
            String position;
            @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
            String mode;
            @Override public void run() {
                String q = "?code=" + encode(code) + "&decision=" + encode(decision);
                if (confidence != null) q += "&confidence=" + confidence;
                if (position != null) q += "&position=" + position;
                if (mode != null) q += "&mode=" + mode;
                String json = get("/portfolio/execute" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "交易执行: " + attr(json, "decision") + " " + encode(code)
                    + "  仓位:" + attr(json, "position") + "%  置信度:" + attr(json, "confidence") + "%" + RESET);
                printWrapped(attr(json, "reasoning"), 80, "  ");
            }
        }
    }

    @Command(name = "overview", description = "自选概览（含实时行情）")
    static class Overview implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @Override public void run() {
            String json = get("/watchlist/overview/" + market);
            if (json == null) return;
            var stocks = extractArray(json, "stocks");
            if (stocks.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + market + " 概览 ━━━" + RESET);
            for (String s : stocks) {
                String c = extractStr(s, "code"), n = extractStr(s, "name");
                String p = extractStr(s, "price"), ch = extractStr(s, "changePct");
                String pe = extractStr(s, "pe"), dec = extractStr(s, "lastDecision");
                String color = ch.startsWith("-") ? "" : GREEN;
                println("  " + c + "  " + n + "  " + (!p.isEmpty() ? p : "") + color + (!ch.isEmpty() ? " " + ch : "") + RESET + (!dec.isEmpty() ? " " + dec : ""));
            }
        }
    }

    @Command(name = "screen", description = "A 股选股信号")
    static class Screen implements Runnable {
        @Override public void run() {
            String json = get("/screen");
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无信号" + RESET); return; }
            println(CYAN + BOLD + "━━━ 选股信号 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "code") + "  " + extractStr(item, "screenerName")
                    + "  得分: " + extractStr(item, "score") + "  " + extractStr(item, "reason"));
        }
    }

    @Command(name = "backtest", aliases = "b", description = "回测 [code] 或 batch [market] 或 --strategy")
    static class Backtest implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE/MARKET", arity = "0..1") String param;
        @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD")
        String from;
        @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD")
        String to;
        @CommandLine.Option(names = {"--batch"}, description = "批量回测所有自选")
        boolean batch;
        @CommandLine.Option(names = {"--csv"}, description = "以 CSV 格式输出批量回测")
        boolean csv;
        // ── 策略回测 ──
        @CommandLine.Option(names = {"--strategy"}, description = "策略回测: value/momentum/garp")
        String strategy;
        @CommandLine.Option(names = {"--topN"}, description = "持仓数量 (默认 5)")
        int topN = 5;
        @CommandLine.Option(names = {"--latest"}, description = "查看最近策略回测结果")
        boolean latest;
        @CommandLine.Option(names = {"--timing5"}, description = "择时满仓阈值 (默认 75)")
        int timing5 = 75;
        @CommandLine.Option(names = {"--timing3"}, description = "择时半仓阈值 (默认 60)")
        int timing3 = 60;
        @CommandLine.Option(names = {"--timing1"}, description = "择时谨慎阈值 (默认 45)")
        int timing1 = 45;
        @Override public void run() {
            // ── 策略回测 ──
            if (strategy != null || latest) {
                if (latest) {
                    String json = get("/backtest/latest");
                    if (json == null) return;
                    println(BOLD + "━━━ 最近策略回测 ━━━" + RESET);
                    println("策略: " + extractStr(json, "strategyId"));
                    println("总收益: " + pct(extractStr(json, "metrics.totalReturn")));
                    println("基准:   " + pct(extractStr(json, "metrics.benchmarkReturn")));
                    println("超额:   " + pct(extractStr(json, "metrics.alpha")));
                    println("夏普:   " + extractStr(json, "metrics.sharpe"));
                    println("Sortino:" + extractStr(json, "metrics.sortino"));
                    println("最大回撤:" + pct(extractStr(json, "metrics.maxDrawdown")));
                    println("胜率:   " + pct(extractStr(json, "metrics.winRate")));
                    println("交易:   " + extractStr(json, "metrics.totalTrades"));
                    return;
                }
                String q = "?strategy=" + strategy + "&topN=" + topN
                    + "&timing5=" + timing5 + "&timing3=" + timing3 + "&timing1=" + timing1;
                if (from != null) q += "&start=" + from;
                if (to != null) q += "&end=" + to;
                println("策略回测 " + strategy + " topN=" + topN + " ...");
                String json = get("/backtest/run" + q, "POST");
                if (json == null) return;
                println(GREEN + "━━━ 回测完成 " + strategy + " ━━━" + RESET);
                println("总收益: " + pct(extractStr(json, "metrics.totalReturn")) + "  基准: " + pct(extractStr(json, "metrics.benchmarkReturn")));
                println("超额:   " + pct(extractStr(json, "metrics.alpha")) + "  夏普: " + extractStr(json, "metrics.sharpe"));
                println("Sortino:" + extractStr(json, "metrics.sortino") + "  Calmar:" + extractStr(json, "metrics.calmar"));
                println("最大回撤:" + pct(extractStr(json, "metrics.maxDrawdown")) + "  胜率: " + pct(extractStr(json, "metrics.winRate")));
                println("交易:   " + extractStr(json, "metrics.totalTrades") + "  周期: " + extractStr(json, "metrics.totalPeriods"));
                return;
            }
            // ── 原有回测 ──
            if (param == null) { err("需要参数: CODE/MARKET 或 --strategy"); return; }
            String q = "";
            if (from != null) q += (q.isEmpty() ? "" : "&") + "from=" + from;
            if (to != null) q += (q.isEmpty() ? "" : "&") + "to=" + to;
            if (!q.isEmpty()) q = "?" + q;
            if (batch) {
                String path = csv ? "/backtest/batch/" + param + "/csv" : "/backtest/batch/" + param;
                if (!q.isEmpty() && csv) path += q;
                else if (!q.isEmpty()) path += q;
                String json = get(path + (q.isEmpty() ? "" : path.contains("?") ? "" : q));
                if (json == null) return;
                if (csv) { println(json); return; }
                var results = extractArray(json, "results");
                println(BOLD + "━━━ 批量回测 " + param + " ━━━" + RESET);
                println("期间:      " + extractStr(json, "from") + " → " + extractStr(json, "to"));
                println("股票数:    " + extractStr(json, "stocks"));
                println("总次数:    " + extractStr(json, "totalRuns"));
                println("总胜率:    " + extractStr(json, "overallWinRate"));
                println("总收益:    " + extractStr(json, "overallReturn") + "\n");
                for (String r : results)
                    println("  " + extractStr(r, "code") + "  " + extractStr(r, "decision")
                        + "  " + extractStr(r, "winRate") + "  " + extractStr(r, "avgReturn"));
            } else {
                String json = get("/backtest/" + param + q);
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 回测 " + param + " ━━━" + RESET);
                println("期间:   " + extractStr(json, "from") + " → " + extractStr(json, "to"));
                println("诊断:   " + extractStr(json, "decision") + " (" + extractStr(json, "confidence") + "%)");
                println("总次数: " + extractStr(json, "totalRuns"));
                println("胜率:   " + extractStr(json, "winRate"));
                println("收益:   " + extractStr(json, "avgReturn"));
            }
        }
    }

    @Command(name = "calibrate", aliases = "cal", description = "校准因子权重（网格搜索+自动保存）")
    static class Calibrate implements Runnable {
        @CommandLine.Option(names = {"--strategy"}, description = "策略: value/momentum/garp (默认 momentum)")
        String strategy = "momentum";
        @CommandLine.Option(names = {"--steps"}, description = "网格步数 (默认 1, 约7个候选)")
        int steps = 1;
        @CommandLine.Option(names = {"--train-start"}, description = "训练集开始 YYYY-MM-DD")
        String trainStart;
        @CommandLine.Option(names = {"--train-end"},   description = "训练集结束 YYYY-MM-DD")
        String trainEnd;
        @CommandLine.Option(names = {"--test-start"},  description = "测试集开始 YYYY-MM-DD")
        String testStart;
        @CommandLine.Option(names = {"--test-end"},    description = "测试集结束 YYYY-MM-DD")
        String testEnd;
        @Override public void run() {
            String q = "?strategy=" + strategy + "&steps=" + steps;
            if (trainStart != null) q += "&trainStart=" + trainStart;
            if (trainEnd   != null) q += "&trainEnd=" + trainEnd;
            if (testStart  != null) q += "&testStart=" + testStart;
            if (testEnd    != null) q += "&testEnd=" + testEnd;
            println("校准 " + strategy + " (steps=" + steps + ") ...");
            String json = get("/batch/calibrate" + q, "POST");
            if (json == null) return;
            println(GREEN + "━━━ 校准完成" + RESET);
            println("候选数:    " + extractStr(json, "candidates"));
            println("基准:      " + extractStr(json, "benchmark"));
            println("最优权重:  " + extractStr(json, "bestWeights"));
            println("最优夏普:  " + extractStr(json, "bestSharpe"));
            println("校准评分:  " + extractStr(json, "bestScore"));
            println("过拟合:    " + extractStr(json, "overfit"));
            println("自动保存:  " + extractStr(json, "autoSaved"));
            println("训练:      " + extractStr(json, "trainStart") + " ~ " + extractStr(json, "trainEnd"));
            println("测试:      " + extractStr(json, "testStart") + " ~ " + extractStr(json, "testEnd"));
        }
    }

    @Command(name = "weights", description = "查看/重置因子权重")
    static class Weights implements Runnable {
        @CommandLine.Option(names = {"--reset"}, description = "重置指定策略的权重到内置默认值")
        String reset;
        @Override public void run() {
            if (reset != null) {
                String json = get("/batch/weights/reset?strategy=" + reset, "POST");
                if (json == null) return;
                println("已重置 " + reset + " 到内置默认权重");
                return;
            }
            String json = get("/batch/weights");
            if (json == null) return;
            println(BOLD + "━━━ 当前有效权重 ━━━" + RESET);
            for (String key : new String[]{"momentum","value","garp"}) {
                println("\n" + CYAN + "■ " + key + RESET);
                println("  内置:    " + extractStr(json, key + ".builtin"));
                String cal = extractStr(json, key + ".calibrated");
                if (!"none".equals(cal)) {
                    println("  校准:    " + cal);
                    println("  校准夏普:" + extractStr(json, key + ".calibratedSharpe"));
                    println("  校准日期:" + extractStr(json, key + ".calibratedAt"));
                }
                println("  → 生效:  " + extractStr(json, key + ".effective"));
            }
        }
    }

    @Command(name = "compare", description = "多股对比")
    static class Compare implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODES", arity = "2..", description = "至少 2 只股票代码")
        List<String> codes;
        @Override public void run() {
            String q = "?codes=" + String.join(",", codes);
            String json = get("/compare" + q);
            if (json == null) return;
            var stocks = extractArray(json, "stocks");
            if (stocks.isEmpty()) return;
            println(CYAN + BOLD + "━━━ 对比 ━━━" + RESET);
            for (String s : stocks) {
                String c = extractStr(s, "code"), dec = extractStr(s, "decision");
                String conf = extractStr(s, "confidence"), pos = extractStr(s, "position");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + c + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
            }
        }
    }

    @Command(name = "sentiment", description = "情绪温度计")
    static class Sentiment implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @Override public void run() {
            String json = get("/sentiment/" + market);
            if (json == null) return;
            println(BOLD + "━━━ " + market + " 情绪 ━━━" + RESET);
            println("看多:   " + extractStr(json, "bullish") + "  看空: " + extractStr(json, "bearish"));
            println("中性:   " + extractStr(json, "neutral") + "  温度: " + extractStr(json, "temperature"));
        }
    }

    @Command(name = "alerts", description = "价格预警")
    static class Alerts implements Runnable {
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加预警（股票代码）")
        String add;
        @CommandLine.Option(names = {"-p", "--price"}, description = "触发价格")
        String price;
        @CommandLine.Option(names = {"-d", "--dir"}, description = "方向: above/below")
        String dir;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除预警（代码）")
        String remove;
        @Override public void run() {
            if (add != null) {
                if (price == null) { println(RED + "必须指定 --price" + RESET); return; }
                get("/alerts?code=" + add + "&target=" + price + "&direction=" + (dir != null ? dir : "above"), "POST");
                println(GREEN + "已添加预警: " + add + " " + (dir != null ? dir : "above") + " " + price + RESET);
            } else if (remove != null) {
                get("/alerts/remove?code=" + remove);
                println(RED + "已删除预警: " + remove + RESET);
            } else {
                String json = get("/alerts");
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无预警" + RESET); return; }
                println(CYAN + BOLD + "━━━ 价格预警 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "direction") + " " + extractStr(item, "targetPrice"));
            }
        }
    }

    @Command(name = "collect", description = "触发数据采集")
    static class Collect implements Runnable {
        @CommandLine.Option(names = {"-c", "--code"}, description = "单只股票代码")
        String code;
        @CommandLine.Option(names = {"--stats"}, description = "查看采集统计")
        boolean stats;
        @CommandLine.Option(names = {"--freshness"}, description = "查看数据新鲜度")
        boolean freshness;
        @CommandLine.Option(names = {"--backfill"}, description = "启动全量数据预拉取")
        boolean backfill;
        @CommandLine.Option(names = {"--phases"}, description = "预拉取阶段: stock_info,kline_daily,fundamentals,news,fundflow (默认全部)")
        String phases;
        @CommandLine.Option(names = {"--codes"}, description = "限定股票列表，逗号分隔")
        String stockCodes;
        @CommandLine.Option(names = {"--since"}, description = "回填起始日期 (yyyy-MM-dd)，已有覆盖则跳过")
        String since;
        @CommandLine.Option(names = {"--backfill-status"}, description = "查看预拉取进度")
        boolean backfillStatus;
        @Override public void run() {
            if (stats) {
                String json = get("/data/stats");
                if (json == null) return;
                println(BOLD + "━━━ 采集统计 ━━━" + RESET);
                println("总股票数: " + extractStr(json, "totalStocks"));
                println("已采集:   " + extractStr(json, "collected") + "  最新日期: " + extractStr(json, "latestDate"));
                return;
            }
            if (freshness) {
                String json = get("/data/freshness");
                if (json == null) return;
                println(BOLD + "━━━ 数据新鲜度 ━━━" + RESET);
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "name")
                        + "  最新: " + extractStr(item, "latestDate") + "  " + extractStr(item, "status"));
                return;
            }
            if (backfillStatus) {
                String json = get("/data/backfill/progress");
                if (json == null) return;
                println(BOLD + "━━━ 预拉取进度 ━━━" + RESET);
                println("状态: " + extractStr(json, "status") + "  |  运行中: " + extractStr(json, "running"));
                // 打印各阶段进度（JSON 块）
                int idx = json.indexOf("\"phases\":");
                if (idx > 0) {
                    String rest = json.substring(idx + 9);
                    int brace = 0;
                    StringBuilder phaseBlock = new StringBuilder();
                    for (int i = 0; i < rest.length(); i++) {
                        char c = rest.charAt(i);
                        if (c == '{') brace++;
                        if (brace > 0) {
                            phaseBlock.append(c);
                            if (c == '}') {
                                brace--;
                                if (brace == 0) break;
                            }
                        }
                    }
                    println("阶段详情: " + phaseBlock);
                }
                return;
            }
            if (backfill) {
                var q = new StringBuilder();
                if (phases != null) q.append("?phases=").append(phases);
                if (stockCodes != null) q.append(q.length() > 0 ? "&" : "?").append("codes=").append(stockCodes);
                if (since != null) q.append(q.length() > 0 ? "&" : "?").append("since=").append(since);
                String json = get("/data/backfill" + q.toString(), "POST");
                if (json == null) return;
                println(GREEN + "预拉取已启动" + RESET);
                println("状态: " + extractStr(json, "status"));
                return;
            }
            String q = code != null ? "?code=" + code : "";
            String json = get("/data/collect" + q, "POST");
            if (json == null) return;
            println(GREEN + "采集完成: " + extractStr(json, "collected") + " 条" + RESET);
        }
    }

    @Command(name = "pulse", description = "市场脉动")
    static class Pulse implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/pulse/" + code);
            if (json == null) return;
            println(BOLD + "━━━ " + code + " 脉动 ━━━" + RESET);
            println("行情:   " + attr(json, "quote").trim().replace("\\n", "\n        "));
            String ld = rawAttr(json, "lastDiagnosis");
            if (!ld.isEmpty()) {
                String dec = between(ld, "\"decision\":\"", "\"");
                String conf = between(ld, "\"confidence\":", ",");
                println("上次:   " + (dec.isEmpty() ? "—" : dec + "  " + conf.strip() + "%"));
            }
        }
    }

    @Command(name = "dag", description = "DAG 拓扑")
    static class Dag implements Runnable {
        @Override public void run() {
            String json = get("/dag");
            if (json == null) return;
            println(CYAN + "light:  " + attr(json, "light") + RESET);
            println(YELLOW + "medium: " + attr(json, "medium") + RESET);
            println(RED + "full:   " + attr(json, "full") + RESET);
        }
    }

    @Command(name = "datafeed", aliases = "df", description = "DataFeed 适配器状态")
    static class DataFeed implements Runnable {
        @CommandLine.Option(names = {"-d", "--detail"}, description = "显示逐适配器健康状态")
        boolean detail;
        @Override public void run() {
            String path = detail ? "/datafeed?detail=adapters" : "/datafeed";
            String json = get(path);
            if (json == null) return;
            println(BOLD + "━━━ DataFeed ━━━" + RESET);
            println("适配器数: " + extractStr(json, "adapterCount"));
            println("数据项:   " + extractStr(json, "lastItemCount"));
            if (detail) {
                var adapters = extractArray(json, "adapters");
                if (!adapters.isEmpty()) {
                    println(BOLD + "适配器详情:" + RESET);
                    for (String a : adapters) {
                        String name = extractStr(a, "name");
                        String status = extractStr(a, "status");
                        String color = "DOWN".equals(status) ? RED : "ok".equals(status) ? GREEN : YELLOW;
                        println("  " + color + name + " [" + status + "]" + RESET);
                    }
                }
            }
        }
    }

    @Command(name = "status", description = "服务状态（综合）")
    static class Status implements Runnable {
        @CommandLine.Option(names = {"-a", "--all"}, description = "显示完整系统健康状态")
        boolean all;
        @Override public void run() {
            if (all) {
                String json = get("/health/all");
                if (json == null) { println(RED + "服务不可用" + RESET); return; }
                println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
                var checks = extractArray(json, "checks");
                if (!checks.isEmpty()) {
                    for (String c : checks) {
                        String name = extractStr(c, "name");
                        String status = extractStr(c, "status");
                        String color = "ok".equals(status) ? GREEN : RED;
                        println("  " + color + name + ": " + status + RESET);
                    }
                } else {
                    for (var entry : extractFields(json).entrySet())
                        println("  " + entry.getKey() + ": " + entry.getValue());
                }
                return;
            }
            String json = get("/analysis/health", "GET", 5000);
            if (json == null) { println(RED + "服务不可用" + RESET); return; }
            String analysis = attr(json, "analysis"), llm = attr(json, "llm");
            println(BOLD + "━━━ 服务状态 ━━━" + RESET);
            println("分析引擎: " + ("ready".equals(analysis) ? GREEN : RED) + analysis + RESET);
            println("LLM:      " + llm);
        }
    }

    @Command(name = "metrics", description = "系统指标")
    static class Metrics implements Runnable {
        @Override public void run() {
            String json = get("/metrics");
            if (json == null) return;
            println(BOLD + "━━━ 系统指标 ━━━" + RESET);
            println("诊股次数: " + extractStr(json, "analysis_count"));
            println("LLM:      " + extractStr(json, "llm"));
            println("辩论轮次: " + extractStr(json, "debate_rounds") + "  风险轮次: " + extractStr(json, "risk_rounds"));
        }
    }

    // ── Memory ─────────────────────────────────────────────

    @Command(name = "memory", aliases = "mem", description = "记忆与反思管理",
             subcommands = {Memory.List.class, Memory.Show.class, Memory.Reflect.class, Memory.Delete.class})
    static class Memory implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "list", aliases = "l", description = "列出所有记忆条目")
        static class List implements Runnable {
            @Override public void run() {
                String json = get("/memory");
                if (json == null) return;
                var entries = extractArray(json, "entries");
                if (entries.isEmpty()) { println(YELLOW + "无记忆条目" + RESET); return; }
                println(CYAN + BOLD + "━━━ 记忆条目 (" + extractStr(json, "count") + ") ━━━" + RESET);
                for (String e : entries) {
                    String c = extractStr(e, "ticker"), d = extractStr(e, "date");
                    String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                    String pending = extractStr(e, "pending");
                    String rr = extractStr(e, "rawReturn");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    String tag = "true".equals(pending) ? YELLOW + " [待反思]" + RESET : "";
                    println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%"
                        + (!rr.isEmpty() ? "  收益:" + rr : "") + tag);
                }
            }
        }

        @Command(name = "show", aliases = "s", description = "查看单条记忆")
        static class Show implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @Override public void run() {
                String json = get("/memory/" + code);
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + BOLD + "━━━ 记忆: " + attr(json, "ticker") + " ━━━" + RESET);
                println("日期:     " + attr(json, "date"));
                println("决策:     " + attr(json, "decision") + "  置信度: " + attr(json, "confidence") + "%  仓位: " + attr(json, "position") + "%");
                String pending = attr(json, "pending");
                if ("true".equals(pending)) println(YELLOW + "状态:     待反思中" + RESET);
                String rr = attr(json, "rawReturn");
                if (!rr.isEmpty()) println("收益:     " + rr + "  α收益: " + attr(json, "alphaReturn") + "  持有: " + attr(json, "holdingDays") + "天");
                String rfl = attr(json, "reflection");
                if (!rfl.isEmpty()) {
                    println(BOLD + "反思:" + RESET);
                    printWrapped(rfl, 80, "  ");
                }
                println(BOLD + "推理:" + RESET);
                printWrapped(attr(json, "reasoning"), 80, "  ");
            }
        }

        @Command(name = "reflect", aliases = "r", description = "触发反思")
        static class Reflect implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK")
            String market;
            @Override public void run() {
                String q = market != null ? "?market=" + market : "";
                String json = get("/memory/" + code + "/reflect" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "反思完成: " + attr(json, "rawReturn") + "  α:" + attr(json, "alphaReturn") + RESET);
                println("反思内容:");
                printWrapped(attr(json, "reflection"), 80, "  ");
            }
        }

        @Command(name = "delete", aliases = "d", description = "删除记忆条目")
        static class Delete implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @Override public void run() {
                String json = get("/memory/" + code, "DELETE");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "已删除: " + code + RESET);
            }
        }
    }

    // ── History ─────────────────────────────────────────────

    @Command(name = "history", aliases = "hist", description = "诊股历史",
             subcommands = {History.Range.class})
    static class History implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/analysis/" + code + "/history?limit=" + limit);
            if (json == null) return;
            var entries = extractArray(json, null);
            if (entries.isEmpty()) { println(YELLOW + "无历史记录" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " 诊股历史 ━━━" + RESET);
            for (String e : entries) {
                String d = extractStr(e, "date"), dec = extractStr(e, "decision");
                String conf = extractStr(e, "confidence"), pos = extractStr(e, "position");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + d + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
            }
        }

        @Command(name = "range", aliases = "r", description = "跨股票历史查询")
        static class Range implements Runnable {
            @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK", required = true)
            String market;
            @CommandLine.Option(names = {"-s", "--style"}, description = "投资风格")
            String style;
            @CommandLine.Option(names = {"-f", "--from"}, description = "开始日期 YYYY-MM-DD")
            String from;
            @CommandLine.Option(names = {"-t", "--to"}, description = "结束日期 YYYY-MM-DD")
            String to;
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 20)")
            int limit = 20;
            @Override public void run() {
                String q = "?market=" + market + "&limit=" + limit;
                if (style != null) q += "&style=" + style;
                if (from != null) q += "&from=" + from;
                if (to != null) q += "&to=" + to;
                String json = get("/analysis/history" + q);
                if (json == null) return;
                var entries = extractArray(json, "entries");
                if (entries.isEmpty()) { println(YELLOW + "无历史记录" + RESET); return; }
                println(CYAN + BOLD + "━━━ 跨股票历史 (" + extractStr(json, "count") + ") ━━━" + RESET);
                for (String e : entries) {
                    String c = extractStr(e, "code"), d = extractStr(e, "date");
                    String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%");
                }
            }
        }
    }

    // ── ReRun ───────────────────────────────────────────────

    @Command(name = "rerun", description = "重新诊股")
    static class ReRun implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @Override public void run() {
            String q = mode != null ? "?mode=" + mode : "";
            String json = get("/analysis/" + code + "/rerun" + q, "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + "重新诊股完成: " + attr(json, "rerun") + " → " + attr(json, "decision")
                + "  " + attr(json, "confidence") + "%  仓位:" + attr(json, "position") + "%" + RESET);
        }
    }

    // ═══════════════════════════════════════════════════════════
    // NEW COMMANDS
    // ═══════════════════════════════════════════════════════════

    @Command(name = "trend", description = "诊断趋势")
    static class Trend implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/analysis/" + code + "/trend");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ " + code + " 诊断趋势 ━━━" + RESET);
            println("股票:     " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
            println("覆盖期:   " + attr(json, "period") + "  诊断次数: " + attr(json, "count"));
            String dir = attr(json, "direction");
            if (!dir.isEmpty()) println("趋势方向: " + dir);
            println("最近决策: " + attr(json, "latestDecision") + "  置信度: " + attr(json, "latestConfidence") + "%");
            String acc = attr(json, "accuracy");
            if (!acc.isEmpty()) println("历史准确率: " + acc);
            String summary = attr(json, "summary");
            if (!summary.isEmpty()) { println(BOLD + "趋势摘要:" + RESET); printWrapped(summary, 80, "  "); }
        }
    }

    @Command(name = "report", description = "诊断报告（完整版）")
    static class Report implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/analysis/" + code + "/report");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ " + code + " 诊断报告 ━━━" + RESET);
            println("股票:   " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
            println("日期:   " + attr(json, "date") + "  模式: " + attr(json, "mode"));
            String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
            String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
            println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%");
            String exec = attr(json, "executionAdvice");
            if (!exec.isEmpty()) { println(BOLD + "执行建议:" + RESET); printWrapped(exec, 80, "  "); }
            // Try to print analyst sections
            var sections = extractArray(json, "sections");
            if (!sections.isEmpty()) {
                println(BOLD + "分析章节 (" + sections.size() + "):" + RESET);
                for (String sec : sections)
                    println("  " + BOLD + extractStr(sec, "title") + RESET + "  —  " + extractStr(sec, "summary"));
            }
            String reasoning = attr(json, "reasoning");
            if (!reasoning.isEmpty()) { println(BOLD + "推理:" + RESET); printWrapped(reasoning, 80, "  "); }
        }
    }

    @Command(name = "batch", description = "批量诊股 / 量化评分")
    static class Batch implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET", arity = "0..1") String market;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @CommandLine.Option(names = {"--status"}, description = "查询批量诊股状态（需要 --batch-id）")
        String batchId;
        @CommandLine.Option(names = {"--id"}, description = "任务 ID（与 --status 配合）")
        String taskId;
        // ── 量化评分选项 ──
        @CommandLine.Option(names = {"--score"}, description = "启动全量量化评分（无 LLM）")
        boolean score;
        @CommandLine.Option(names = {"--scores"}, description = "查询评分结果")
        boolean queryScores;
        @CommandLine.Option(names = {"--top"}, description = "返回前 N 名（默认 50）")
        int topN = 50;
        @CommandLine.Option(names = {"--strategy"}, description = "策略筛选: value/momentum/garp")
        String strategy;
        @CommandLine.Option(names = {"--scoredate"}, description = "评分日期（默认 latest）")
        String scoreDate;
        @CommandLine.Option(names = {"--recommend"}, description = "查看今日荐股")
        boolean recommend;
        @Override public void run() {
            // ── 今日荐股 ──
            if (recommend) {
                String json = get("/batch/recommendations");
                if (json == null) return;
                println(BOLD + "━━━ 今日荐股 ━━━" + RESET);
                var overall = extractArray(json, "overall");
                if (overall.isEmpty()) { println(YELLOW + "暂无荐股数据" + RESET); return; }
                for (String r : overall) {
                    String c = extractStr(r, "code"), n = extractStr(r, "name");
                    String sig = extractStr(r, "signal"), score = extractStr(r, "score");
                    String reason = extractStr(r, "reason");
                    String color = "SELL".equals(sig) ? RED : "BUY".equals(sig) ? GREEN
                        : "OVERWEIGHT".equals(sig) ? GREEN : YELLOW;
                    println("  " + c + " " + n + "  " + color + sig + RESET + " (" + score + ")");
                    println("    " + reason);
                }
                return;
            }
            // ── 全量量化评分 ──
            if (score) {
                String json = get("/batch/run", "POST");
                if (json == null) return;
                println(GREEN + "量化评分已启动" + RESET);
                println("状态: " + extractStr(json, "status"));
                println("已评分: " + extractStr(json, "totalScored") + " 只股票");
                return;
            }
            if (queryScores) {
                String q = "?topN=" + topN;
                if (strategy != null) q += "&strategy=" + strategy;
                if (scoreDate != null) q += "&date=" + scoreDate;
                String json = get("/batch/scores" + q);
                if (json == null) return;
                println(BOLD + "━━━ 量化评分 Top " + topN + " ━━━" + RESET);
                println("策略: " + (strategy != null ? strategy : "全部"));
                var scores = extractArray(json, "scores");
                if (scores.isEmpty()) { println(YELLOW + "暂无评分数据" + RESET); return; }
                for (int i = 0; i < scores.size() && i < topN; i++) {
                    String s = scores.get(i);
                    String c = extractStr(s, "code"), n = extractStr(s, "name");
                    String comp = extractStr(s, "compositeScore"), tech = extractStr(s, "techScore");
                    String fund = extractStr(s, "fundamentalScore");
                    double cs = comp.isEmpty() ? 0 : Double.parseDouble(comp);
                    String color = cs >= 70 ? GREEN : cs >= 55 ? YELLOW : RESET;
                    println("  " + (i+1) + ". " + c + " " + n + "  " + color + comp + RESET
                        + " (技术:" + tech + " 基本:" + fund + ")");
                }
                return;
            }
            // ── 传统 LLM 批量诊股 ──
            if (market == null) {
                println(RED + "需要指定市场 (CN/US/HK) 或使用 --score/--scores" + RESET);
                return;
            }
            if (batchId != null) {
                String q = "?batchId=" + encode(batchId);
                if (taskId != null) q += "&taskId=" + taskId;
                String json = get("/analysis/batch/status" + q, "POST");
                if (json == null) return;
                println(BOLD + "━━━ 批量诊股状态 ━━━" + RESET);
                println("任务 ID:  " + extractStr(json, "batchId"));
                println("状态:     " + extractStr(json, "status"));
                println("完成:     " + extractStr(json, "completed") + "/" + extractStr(json, "total"));
                return;
            }
            String q = mode != null ? "?mode=" + mode : "";
            String json = get("/analysis/batch/" + market + q);
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 批量诊股 " + market + " ━━━" + RESET);
            var results = extractArray(json, "results");
            if (!results.isEmpty()) {
                println("股票数: " + results.size());
                for (String r : results) {
                    String c = extractStr(r, "code"), dec = extractStr(r, "decision");
                    String conf = extractStr(r, "confidence");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    println("  " + c + "  " + color + dec + RESET + "  " + conf + "%");
                }
            }
        }
    }

    @Command(name = "latest", description = "获取最新诊断结果")
    static class Latest implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/analysis/" + code + "/latest");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ " + code + " 最新诊断 ━━━" + RESET);
            println("日期:   " + attr(json, "date") + "  风格: " + attr(json, "style"));
            String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
            String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
            println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%");
            String reason = attr(json, "reasoning");
            if (!reason.isEmpty()) { println(BOLD + "推理:" + RESET); printWrapped(reason, 80, "  "); }
        }
    }

    @Command(name = "health-all", description = "系统综合健康状态")
    static class HealthAll implements Runnable {
        @Override public void run() {
            String json = get("/health/all");
            if (json == null) { println(RED + "服务不可用" + RESET); return; }
            println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
            var checks = extractArray(json, "checks");
            if (!checks.isEmpty()) {
                for (String c : checks) {
                    String name = extractStr(c, "name");
                    String status = extractStr(c, "status");
                    String color = "ok".equals(status) ? GREEN : status.contains("DOWN") ? RED : YELLOW;
                    String detail = extractStr(c, "detail");
                    println("  " + color + name + ": " + status + RESET + (!detail.isEmpty() ? "  " + detail : ""));
                }
            } else {
                for (var entry : extractFields(json).entrySet())
                    println("  " + entry.getKey() + ": " + entry.getValue());
            }
        }
    }

    @Command(name = "stats", description = "分析引擎统计")
    static class AnalysisStats implements Runnable {
        @Override public void run() {
            String json = get("/analysis/stats");
            if (json == null) return;
            println(BOLD + "━━━ 分析引擎统计 ━━━" + RESET);
            println("总诊断次数: " + extractStr(json, "totalDiagnoses"));
            println("总股票数:   " + extractStr(json, "totalStocks"));
            println("最新诊断:   " + extractStr(json, "latestDate"));
            var decisions = extractArray(json, "decisions");
            if (!decisions.isEmpty()) {
                println(BOLD + "决策分布:" + RESET);
                for (String d : decisions)
                    println("  " + extractStr(d, "decision") + ": " + extractStr(d, "count"));
            }
        }
    }

    @Command(name = "recent", description = "最近诊断记录")
    static class Recent implements Runnable {
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/analysis/latest?limit=" + limit);
            if (json == null) return;
            var entries = extractArray(json, null);
            if (entries.isEmpty()) { println(YELLOW + "无诊断记录" + RESET); return; }
            println(CYAN + BOLD + "━━━ 最近诊断 (" + entries.size() + ") ━━━" + RESET);
            for (String e : entries) {
                String c = extractStr(e, "code"), d = extractStr(e, "date");
                String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%");
            }
        }
    }

    // ── Sector ───────────────────────────────────────────────

    @Command(name = "sector", description = "板块/行业数据",
             subcommands = {Sector.Trend.class, Sector.Acceleration.class})
    static class Sector implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "trend", aliases = "t", description = "板块趋势")
        static class Trend implements Runnable {
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
            int limit = 10;
            @CommandLine.Option(names = {"-s", "--source"}, description = "数据源 (push2/derived)")
            String source;
            @Override public void run() {
                String q = "?limit=" + limit;
                if (source != null) q += "&source=" + source;
                String json = get("/sectors/trend" + q);
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(CYAN + BOLD + "━━━ 板块趋势 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "name") + "  " + extractStr(item, "changePct")
                        + "%  " + extractStr(item, "turnover"));
            }
        }

        @Command(name = "acc", aliases = "acceleration", description = "板块加速度（动量排序）")
        static class Acceleration implements Runnable {
            @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
            int limit = 10;
            @Override public void run() {
                String json = get("/sectors/acceleration?limit=" + limit);
                if (json == null) return;
                var items = extractArray(json, "sectors");
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(CYAN + BOLD + "━━━ 板块加速度 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "name") + "  加速度: " + extractStr(item, "acceleration")
                        + "  趋势: " + extractStr(item, "trend"));
            }
        }
    }

    // ── Profile ──────────────────────────────────────────────

    @Command(name = "profile", description = "用户画像管理",
             subcommands = {Profile.Get.class, Profile.Update.class,
                            Profile.GuidanceStart.class, Profile.GuidanceAnswer.class,
                            Profile.GuidanceConfirm.class})
    static class Profile implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "get", aliases = "g", description = "查看当前画像")
        static class Get implements Runnable {
            @Override public void run() {
                String json = get("/profile");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 用户画像 ━━━" + RESET);
                println("风格:     " + attr(json, "style"));
                println("名称:     " + attr(json, "name"));
                println("风险等级: " + attr(json, "riskLevel"));
                String desc = attr(json, "description");
                if (!desc.isEmpty()) { println("描述:"); printWrapped(desc, 80, "  "); }
            }
        }

        @Command(name = "update", aliases = "u", description = "更新画像")
        static class Update implements Runnable {
            @CommandLine.Option(names = {"-s", "--style"}, description = "momentum/value/garp/quant")
            String style;
            @CommandLine.Option(names = {"-n", "--name"}, description = "显示名称")
            String name;
            @CommandLine.Option(names = {"-r", "--risk"}, description = "风险等级 low/medium/high")
            String risk;
            @Override public void run() {
                String q = "";
                if (style != null) q += "style=" + style;
                if (name != null) q += (q.isEmpty() ? "" : "&") + "name=" + encode(name);
                if (risk != null) q += (q.isEmpty() ? "" : "&") + "riskLevel=" + risk;
                if (q.isEmpty()) { println(YELLOW + "至少指定一个更新项" + RESET); return; }
                String json = get("/profile?" + q, "PUT");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "画像已更新: " + attr(json, "style") + " / " + attr(json, "name") + RESET);
            }
        }

        @Command(name = "guidance-start", aliases = "gs", description = "开始画像引导")
        static class GuidanceStart implements Runnable {
            @Override public void run() {
                String json = get("/profile/guidance/start", "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 画像引导 ━━━" + RESET);
                println("问题: " + attr(json, "question"));
                println("会话: " + attr(json, "sessionId"));
            }
        }

        @Command(name = "guidance-answer", aliases = "ga", description = "回答引导问题")
        static class GuidanceAnswer implements Runnable {
            @CommandLine.Parameters(paramLabel = "ANSWER") String answer;
            @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
            String sessionId;
            @Override public void run() {
                String json = get("/profile/guidance/answer?sessionId=" + encode(sessionId) + "&answer=" + encode(answer), "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                String nextQ = attr(json, "question");
                String done = attr(json, "done");
                if ("true".equals(done)) {
                    println(GREEN + "引导完成!" + RESET);
                    println("风格: " + attr(json, "style") + "  风险: " + attr(json, "riskLevel"));
                } else {
                    println("下一问题: " + nextQ);
                }
            }
        }

        @Command(name = "guidance-confirm", aliases = "gc", description = "确认画像")
        static class GuidanceConfirm implements Runnable {
            @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
            String sessionId;
            @Override public void run() {
                String json = get("/profile/guidance/confirm?sessionId=" + encode(sessionId), "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "画像已确认: " + attr(json, "style") + " / " + attr(json, "name") + RESET);
            }
        }
    }

    // ── Data ─────────────────────────────────────────────────

    @Command(name = "data", description = "数据统计信息",
             subcommands = {Data.Stats.class, Data.Freshness.class})
    static class Data implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }

        @Command(name = "stats", aliases = "s", description = "采集统计")
        static class Stats implements Runnable {
            @Override public void run() {
                String json = get("/data/stats");
                if (json == null) return;
                println(BOLD + "━━━ 采集统计 ━━━" + RESET);
                println("总股票数: " + extractStr(json, "totalStocks"));
                println("已采集:   " + extractStr(json, "collected") + "  最新日期: " + extractStr(json, "latestDate"));
            }
        }

        @Command(name = "freshness", aliases = "f", description = "数据新鲜度")
        static class Freshness implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码")
            String code;
            @Override public void run() {
                String q = code != null ? "?code=" + code : "";
                String json = get("/data/freshness" + q);
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(BOLD + "━━━ 数据新鲜度 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "name")
                        + "  最新: " + extractStr(item, "latestDate") + "  " + extractStr(item, "status"));
            }
        }
    }

    // ── Shared ─────────────────────────────────────────────

    static String get(String path) { return get(path, "GET", 180_000); }
    static String get(String path, String method) { return get(path, method, 180_000); }
    static String get(String path, String method, int timeout) {
        try {
            var req = HttpRequest.newBuilder().uri(URI.create(apiBase + path))
                .timeout(Duration.ofMillis(timeout));
            if ("POST".equals(method)) req = req.POST(HttpRequest.BodyPublishers.noBody());
            else if ("PUT".equals(method)) req = req.PUT(HttpRequest.BodyPublishers.noBody());
            else if ("DELETE".equals(method)) req = req.DELETE();
            else req = req.GET();
            var resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 503) {
                println(YELLOW + "服务不可用: LLM 未配置" + RESET); return null;
            }
            if (resp.statusCode() == 500) {
                println(RED + "服务错误: " + resp.body() + RESET); return null;
            }
            return resp.body();
        } catch (ConnectException e) {
            println(RED + "无法连接: " + apiBase.replace("/api","") + " — 后端未启动" + RESET);
            return null;
        } catch (Exception e) {
            println(RED + "错误: " + e.getMessage() + RESET);
            return null;
        }
    }

    @Override public void run() { CommandLine.usage(this, System.out); }

    public static void main(String[] args) {
        try { System.setOut(new PrintStream(System.out, true, "UTF-8")); } catch (Exception e) {}
        int exitCode = new CommandLine(new Fa()).execute(args);
        System.exit(exitCode);
    }

    // ── Helpers ────────────────────────────────────────────

    static String attr(String json, String key) {
        if (json == null) return "";
        String q = "\"" + key + "\":\"";
        int i = json.indexOf(q);
        if (i >= 0) {
            i += q.length();
            int end = json.indexOf('"', i);
            return end > i ? json.substring(i, end) : "";
        }
        q = "\"" + key + "\":";
        i = json.indexOf(q);
        if (i >= 0) {
            i += q.length();
            String v = json.substring(i, Math.min(i + 20, json.length())).strip();
            if (v.startsWith("null")) return "";
            int end = indexOfToken(json, i);
            return end > i ? json.substring(i, end).strip() : "";
        }
        return "";
    }

    static String extractStr(String json, String key) { return attr(json, key); }
    static String pct(String s) {
        if (s == null || s.isBlank()) return "—";
        try { return String.format("%+.2f%%", Double.parseDouble(s) * 100); }
        catch (NumberFormatException e) { return s; }
    }

    static Map<String, String> extractFields(String json) {
        var map = new LinkedHashMap<String, String>();
        String s = json;
        int idx = s.indexOf("\"date\"");
        if (idx >= 0) s = s.substring(idx + 7);
        idx = s.indexOf(",");
        if (idx < 0) return map;
        s = s.substring(idx + 1);
        var m = java.util.regex.Pattern.compile("\"([a-zA-Z0-9_]+)\":([0-9.\\-eE]+)").matcher(s);
        while (m.find()) map.put(m.group(1), m.group(2));
        return map;
    }

    static List<String> extractArray(String json, String key) {
        var list = new ArrayList<String>();
        if (json == null) return list;
        int i = key != null ? json.indexOf("\"" + key + "\":[") : json.indexOf('[');
        if (key != null && i < 0) i = json.indexOf("\"" + key + "\":["); // same
        if (i < 0) {
            i = json.indexOf('[');
            if (i < 0 || json.charAt(0) != '[' && !json.substring(0, i).strip().isEmpty()) return list;
        } else {
            i = json.indexOf('[', i);
        }
        if (i < 0) return list;
        i++;
        int depth = 0, start = -1;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '{') { if (depth == 0) start = j; depth++; }
            else if (c == '}') { depth--; if (depth == 0 && start >= 0) { list.add(json.substring(start, j + 1)); start = -1; } }
            else if (c == ']' && depth == 0) break;
        }
        return list;
    }

    static String extractArrayStr(String json, String key) {
        if (json == null) return "";
        String k = "\"" + key + "\":[";
        int i = json.indexOf(k);
        if (i < 0) return "";
        i += k.length();
        int end = json.indexOf(']', i);
        return end > i ? json.substring(i, end).replace("\"", "").strip() : "";
    }

    static int indexOfToken(String json, int start) {
        for (int j = start; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == ',' || c == '}' || c == ']' || Character.isWhitespace(c)) return j;
        }
        return json.length();
    }

    static void printWrapped(String s, int width, String indent) {
        if (s == null || s.isBlank()) return;
        for (String line : s.split("\n"))
            println(indent + line.strip());
    }

    static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    static String fmtCap(String v) {
        if (v.isEmpty()) return "";
        try {
            double n = Double.parseDouble(v);
            if (n > 1e12) return String.format("%.2fT", n / 1e12);
            if (n > 1e9) return String.format("%.1fB", n / 1e9);
            if (n > 1e8) return String.format("%.1f亿", n / 1e8);
            return v;
        } catch (Exception e) { return v; }
    }

    static String rawAttr(String json, String key) {
        if (json == null) return "";
        String q = "\"" + key + "\":{";
        int i = json.indexOf(q);
        if (i < 0) return "";
        i += q.length() - 1;
        int depth = 0;
        for (int j = i; j < json.length(); j++) {
            char c = json.charAt(j);
            if (c == '{') depth++;
            else if (c == '}') { depth--; if (depth == 0) return json.substring(i, j + 1); }
        }
        return "";
    }

    static String between(String s, String open, String close) {
        int i = s.indexOf(open);
        if (i < 0) return "";
        i += open.length();
        int end = close != null ? s.indexOf(close, i) : s.length();
        return end > i ? s.substring(i, end) : "";
    }

    static String fmtChg(String c, String o) {
        try {
            double p = (Double.parseDouble(c) - Double.parseDouble(o)) / Double.parseDouble(o) * 100;
            return String.format(" %+.2f%%", p);
        } catch (Exception e) { return ""; }
    }

    static String pad(String s, int n) {
        while (s.length() < n) s = " " + s;
        return s;
    }

    static void err(String json) {
        println(RED + "错误: " + attr(json, "error") + RESET);
        String help = attr(json, "help");
        if (!help.isBlank()) println(YELLOW + help + RESET);
    }

    static void println(String s) { System.out.println(s); }
}
