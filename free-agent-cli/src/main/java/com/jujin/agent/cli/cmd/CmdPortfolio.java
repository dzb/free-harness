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
    @Command(name = "portfolio", aliases = "pf", description = "虚拟持仓",
             subcommands = {CmdPortfolioExecute.class})
public final class CmdPortfolio extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/portfolio");
            if (json == null) return;
            println(BOLD + "━━━ 虚拟持仓 ━━━" + RESET);
            println("现金:   " + extractStr(json, "cash"));
            println("收益:   " + extractStr(json, "pnl") + "  " + extractStr(json, "pnlPct"));
            String holdingsStr = extractArrayStr(json, "holdings");
            if (!holdingsStr.isEmpty()) {
                println(BOLD + "持仓:" + RESET);
                for (String h : holdingsStr.split("\\},\\{")) {
                    String c = between(h, "\"code\":\"", "\"");
                    String n = between(h, "\"name\":\"", "\"");
                    String s = between(h, "\"shares\":", ",");
                    if (!c.isEmpty()) println("  " + c + "  " + n + "  " + s + "股");
                }
            }
        }

    }
