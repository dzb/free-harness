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
    @Command(name = "health-all", description = "系统综合健康状态")
public final class CmdHealthAll extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/health/all");
            if (json == null) { println(RED + "服务不可用" + RESET); return; }
            println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
            var checks = extractArray(json, "checks");
            if (!checks.isEmpty()) {
                for (String c : checks) {
                    String name = extractStr(c, "name");
                    String status = extractStr(c, "status");
                    String color = "ok".equals(status) ? GREEN : status.contains("DOWN") ? RED : YELLOW;
                    String detail = extractStr(c, "detail");
                    println("  " + color + name + ": " + status + RESET + (!detail.isEmpty() ? "  " + detail : ""));
                }
            } else {
                for (var entry : extractFields(json).entrySet())
                    println("  " + entry.getKey() + ": " + entry.getValue());
            }
        }
    }
