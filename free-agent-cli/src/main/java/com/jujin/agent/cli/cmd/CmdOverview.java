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
    @Command(name = "overview", description = "自选概览（含实时行情）")
public final class CmdOverview extends CliSupport implements Runnable {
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
