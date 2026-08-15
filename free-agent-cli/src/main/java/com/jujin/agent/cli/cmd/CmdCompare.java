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
    @Command(name = "compare", description = "多股对比")
public final class CmdCompare extends CliSupport implements Runnable {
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
