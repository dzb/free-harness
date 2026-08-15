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
    @Command(name = "report", description = "诊断报告（完整版）")
public final class CmdReport extends CliSupport implements Runnable {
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
