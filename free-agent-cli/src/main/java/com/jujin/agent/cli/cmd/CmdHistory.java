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
    @Command(name = "history", aliases = "hist", description = "诊股历史",
             subcommands = {CmdHistoryRange.class})
public final class CmdHistory extends CliSupport implements Runnable {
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

    }
