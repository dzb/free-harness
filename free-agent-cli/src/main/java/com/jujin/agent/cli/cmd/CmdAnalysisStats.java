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
    @Command(name = "stats", description = "分析引擎统计")
public final class CmdAnalysisStats extends CliSupport implements Runnable {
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
