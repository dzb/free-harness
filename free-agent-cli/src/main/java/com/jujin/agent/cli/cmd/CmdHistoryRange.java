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
        @Command(name = "range", aliases = "r", description = "跨股票历史查询")
public final class CmdHistoryRange extends CliSupport implements Runnable {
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
