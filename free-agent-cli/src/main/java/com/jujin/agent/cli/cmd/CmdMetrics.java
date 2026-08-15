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
    @Command(name = "metrics", description = "系统指标")
public final class CmdMetrics extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/metrics");
            if (json == null) return;
            println(BOLD + "━━━ 系统指标 ━━━" + RESET);
            println("诊股次数: " + extractStr(json, "analysis_count"));
            println("LLM:      " + extractStr(json, "llm"));
            println("辩论轮次: " + extractStr(json, "debate_rounds") + "  风险轮次: " + extractStr(json, "risk_rounds"));
        }
    }
