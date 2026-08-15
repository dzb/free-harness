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
    @Command(name = "batch", description = "批量诊股 / 量化评分")
public final class CmdBatch extends CliSupport implements Runnable {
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
