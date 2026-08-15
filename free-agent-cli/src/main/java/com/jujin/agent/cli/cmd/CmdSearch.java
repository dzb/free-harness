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
    @Command(name = "search", aliases = "s", description = "搜索股票")
public final class CmdSearch extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "QUERY") String query;
        @CommandLine.Option(names = {"-l", "--limit"}, description = "最大结果数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/search?q=" + encode(query) + "&limit=" + limit);
            if (json == null) return;
            var results = extractArray(json, "results");
            if (results.isEmpty()) { println(YELLOW + "无匹配结果" + RESET); return; }
            println(CYAN + BOLD + "━━━ 搜索结果: " + extractStr(json, "count") + " 条 ━━━" + RESET);
            for (String r : results)
                println("  " + extractStr(r, "code") + "  " + extractStr(r, "name") + "  [" + extractStr(r, "market") + "]");
        }
    }
