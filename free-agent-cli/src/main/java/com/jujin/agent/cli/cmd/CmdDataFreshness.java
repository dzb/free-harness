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
        @Command(name = "freshness", aliases = "f", description = "数据新鲜度")
public final class CmdDataFreshness extends CliSupport implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码")
            String code;
            @Override public void run() {
                String q = code != null ? "?code=" + code : "";
                String json = get("/data/freshness" + q);
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
                println(BOLD + "━━━ 数据新鲜度 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "name")
                        + "  最新: " + extractStr(item, "latestDate") + "  " + extractStr(item, "status"));
            }
        }
