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
    @Command(name = "collect", description = "触发数据采集")
public final class CmdCollect extends CliSupport implements Runnable {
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
