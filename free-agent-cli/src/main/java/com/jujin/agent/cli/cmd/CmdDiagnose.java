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
    @Command(name = "diag", aliases = "d", description = "诊断股票（同步）")
public final class CmdDiagnose extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @Override public void run() {
            String json = get(aPath(code, mode));
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 诊股报告 ━━━" + RESET);
            println("股票:   " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
            println("日期:   " + attr(json, "date"));
            String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
            String color = dec.contains("SELL") || dec.contains("UNDERWEIGHT") ? RED
                : dec.contains("BUY") || dec.contains("OVERWEIGHT") ? GREEN : YELLOW;
            println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%\n");
            printWrapped(attr(json, "reasoning"), 80, "    ");
        }
    }
