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
        @Command(name = "list", aliases = "l", description = "列出所有记忆条目")
public final class CmdMemoryList extends CliSupport implements Runnable {
            @Override public void run() {
                String json = get("/memory");
                if (json == null) return;
                var entries = extractArray(json, "entries");
                if (entries.isEmpty()) { println(YELLOW + "无记忆条目" + RESET); return; }
                println(CYAN + BOLD + "━━━ 记忆条目 (" + extractStr(json, "count") + ") ━━━" + RESET);
                for (String e : entries) {
                    String c = extractStr(e, "ticker"), d = extractStr(e, "date");
                    String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
                    String pending = extractStr(e, "pending");
                    String rr = extractStr(e, "rawReturn");
                    String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
                    String tag = "true".equals(pending) ? YELLOW + " [待反思]" + RESET : "";
                    println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%"
                        + (!rr.isEmpty() ? "  收益:" + rr : "") + tag);
                }
            }
        }
