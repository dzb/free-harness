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
        @Command(name = "stats", aliases = "s", description = "采集统计")
public final class CmdDataStats extends CliSupport implements Runnable {
            @Override public void run() {
                String json = get("/data/stats");
                if (json == null) return;
                println(BOLD + "━━━ 采集统计 ━━━" + RESET);
                println("总股票数: " + extractStr(json, "totalStocks"));
                println("已采集:   " + extractStr(json, "collected") + "  最新日期: " + extractStr(json, "latestDate"));
            }
        }
