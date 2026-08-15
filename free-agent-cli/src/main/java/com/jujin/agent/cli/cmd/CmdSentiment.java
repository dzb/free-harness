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
    @Command(name = "sentiment", description = "情绪温度计")
public final class CmdSentiment extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @Override public void run() {
            String json = get("/sentiment/" + market);
            if (json == null) return;
            println(BOLD + "━━━ " + market + " 情绪 ━━━" + RESET);
            println("看多:   " + extractStr(json, "bullish") + "  看空: " + extractStr(json, "bearish"));
            println("中性:   " + extractStr(json, "neutral") + "  温度: " + extractStr(json, "temperature"));
        }
    }
