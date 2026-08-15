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
    @Command(name = "screen", description = "A 股选股信号")
public final class CmdScreen extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/screen");
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无信号" + RESET); return; }
            println(CYAN + BOLD + "━━━ 选股信号 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "code") + "  " + extractStr(item, "screenerName")
                    + "  得分: " + extractStr(item, "score") + "  " + extractStr(item, "reason"));
        }
    }
