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
    @Command(name = "weights", description = "查看/重置因子权重")
public final class CmdWeights extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"--reset"}, description = "重置指定策略的权重到内置默认值")
        String reset;
        @Override public void run() {
            if (reset != null) {
                String json = get("/batch/weights/reset?strategy=" + reset, "POST");
                if (json == null) return;
                println("已重置 " + reset + " 到内置默认权重");
                return;
            }
            String json = get("/batch/weights");
            if (json == null) return;
            println(BOLD + "━━━ 当前有效权重 ━━━" + RESET);
            for (String key : new String[]{"momentum","value","garp"}) {
                println("\n" + CYAN + "■ " + key + RESET);
                println("  内置:    " + extractStr(json, key + ".builtin"));
                String cal = extractStr(json, key + ".calibrated");
                if (!"none".equals(cal)) {
                    println("  校准:    " + cal);
                    println("  校准夏普:" + extractStr(json, key + ".calibratedSharpe"));
                    println("  校准日期:" + extractStr(json, key + ".calibratedAt"));
                }
                println("  → 生效:  " + extractStr(json, key + ".effective"));
            }
        }
    }
