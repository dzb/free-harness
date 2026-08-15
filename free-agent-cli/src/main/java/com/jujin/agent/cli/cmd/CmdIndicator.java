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
    @Command(name = "indicator", aliases = "i", description = "技术指标")
public final class CmdIndicator extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-n", "--name"}, description = "macd/rsi/kdj/boll/ma", required = true)
        String name;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "周期 (默认 120)")
        int bars = 120;
        @Override public void run() {
            String json = get(indPath(code, name, bars));
            if (json == null) return;
            var items = extractArray(json, "data");
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " " + name.toUpperCase() + " ━━━" + RESET);
            for (String item : items.subList(Math.max(0, items.size()-15), items.size())) {
                String d = attr(item, "date");
                String line = "  " + d;
                for (var entry : extractFields(item).entrySet())
                    if (!entry.getKey().equals("date"))
                        line += "  " + entry.getKey() + "=" + entry.getValue();
                println(line);
            }
        }
    }
