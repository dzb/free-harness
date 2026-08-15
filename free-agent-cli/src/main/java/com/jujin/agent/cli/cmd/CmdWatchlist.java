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
    @Command(name = "watchlist", aliases = "w", description = "自选管理")
public final class CmdWatchlist extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "MARKET") String market;
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加代码（逗号分隔）")
        String add;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除代码")
        String remove;
        @Override public void run() {
            if (add != null) {
                get("/watchlist/" + market + "?stocks=" + add, "POST");
                println(GREEN + "已添加: " + add + " → " + market + RESET);
            } else if (remove != null) {
                String cur = get("/watchlist/" + market);
                var keep = new ArrayList<String>();
                for (String s : extractArrayStr(cur, "stocks").split(","))
                    if (!s.trim().equals(remove) && !s.trim().isEmpty()) keep.add(s.trim());
                get("/watchlist/" + market + "?stocks=" + encode(String.join(",", keep)), "POST");
                println(RED + "已删除: " + remove + RESET);
            } else {
                String json = get("/watchlist/" + market);
                if (json == null) return;
                String raw = extractArrayStr(json, "stocks");
                println(CYAN + BOLD + "━━━ " + market + " 自选 ━━━" + RESET);
                for (String s : raw.split(",")) println("  " + s.trim());
            }
        }
    }
