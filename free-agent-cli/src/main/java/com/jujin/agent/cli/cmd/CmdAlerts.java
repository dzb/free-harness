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
    @Command(name = "alerts", description = "价格预警")
public final class CmdAlerts extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"-a", "--add"}, description = "添加预警（股票代码）")
        String add;
        @CommandLine.Option(names = {"-p", "--price"}, description = "触发价格")
        String price;
        @CommandLine.Option(names = {"-d", "--dir"}, description = "方向: above/below")
        String dir;
        @CommandLine.Option(names = {"-r", "--remove"}, description = "删除预警（代码）")
        String remove;
        @Override public void run() {
            if (add != null) {
                if (price == null) { println(RED + "必须指定 --price" + RESET); return; }
                get("/alerts?code=" + add + "&target=" + price + "&direction=" + (dir != null ? dir : "above"), "POST");
                println(GREEN + "已添加预警: " + add + " " + (dir != null ? dir : "above") + " " + price + RESET);
            } else if (remove != null) {
                get("/alerts/remove?code=" + remove);
                println(RED + "已删除预警: " + remove + RESET);
            } else {
                String json = get("/alerts");
                if (json == null) return;
                var items = extractArray(json, null);
                if (items.isEmpty()) { println(YELLOW + "无预警" + RESET); return; }
                println(CYAN + BOLD + "━━━ 价格预警 ━━━" + RESET);
                for (String item : items)
                    println("  " + extractStr(item, "code") + "  " + extractStr(item, "direction") + " " + extractStr(item, "targetPrice"));
            }
        }
    }
