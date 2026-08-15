package com.jujin.agent.cli.cmd;

import com.jujin.agent.cli.CliSupport;
import picocli.CommandLine;
import picocli.CommandLine.Command;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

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
import java.util.Objects;
    @Command(name = "backtest", aliases = "b", description = "回测 [code] 或 batch [market] 或 --strategy")
public final class CmdBacktest extends CliSupport implements Runnable {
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
        @CommandLine.Option(names = {"--warmup"}, description = "预热天数 (默认 0)")
        int warmupDays = 0;
        @Override public void run() {
            // ── 策略回测 ──
            if (strategy != null || latest) {
                if (latest) {
                    String json = get("/backtest/latest");
                    if (json == null) return;
                    var o = JsonUtils.parseObject(json);
                    var m = o.getObject("metrics");
                    println(BOLD + "━━━ 最近策略回测 ━━━" + RESET);
                    println("策略: " + o.getString("strategyId"));
                    println("总收益: " + pct(String.valueOf(m.getDouble("totalReturn"))));
                    println("基准:   " + pct(String.valueOf(m.getDouble("benchmarkReturn"))));
                    println("超额:   " + pct(String.valueOf(m.getDouble("alpha"))));
                    println("夏普:   " + fmt(m.getDouble("sharpe")));
                    println("Sortino:" + fmt(m.getDouble("sortino")));
                    println("最大回撤:" + pct(String.valueOf(m.getDouble("maxDrawdown"))));
                    println("胜率:   " + pct(String.valueOf(m.getDouble("winRate"))));
                    println("交易:   " + m.getInt("totalTrades"));
                    return;
                }
                String q = "?strategy=" + strategy + "&topN=" + topN
                    + "&timing5=" + timing5 + "&timing3=" + timing3 + "&timing1=" + timing1
                    + "&warmupDays=" + warmupDays;
                if (from != null) q += "&start=" + from;
                if (to != null) q += "&end=" + to;
                println("策略回测 " + strategy + " topN=" + topN + " ...");
                String json = get("/backtest/run" + q, "POST");
                if (json == null) return;
                var o = JsonUtils.parseObject(json);
                var m = o.getObject("metrics");
                println(GREEN + "━━━ 回测完成 " + strategy + " ━━━" + RESET);
                println("总收益: " + pct(String.valueOf(m.getDouble("totalReturn"))) + "  基准: " + pct(String.valueOf(m.getDouble("benchmarkReturn"))));
                println("超额:   " + pct(String.valueOf(m.getDouble("alpha"))) + "  夏普: " + fmt(m.getDouble("sharpe")));
                println("Sortino:" + fmt(m.getDouble("sortino")) + "  Calmar:" + fmt(m.getDouble("calmar")));
                println("最大回撤:" + pct(String.valueOf(m.getDouble("maxDrawdown"))) + "  胜率: " + pct(String.valueOf(m.getDouble("winRate"))));
                println("交易:   " + m.getInt("totalTrades") + "  周期: " + m.getInt("totalPeriods"));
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
