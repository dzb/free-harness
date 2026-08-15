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
    @Command(name = "kline", aliases = "k", description = "K 线数据")
public final class CmdKLine extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-b", "--bars"}, description = "条数 (默认 30)")
        int bars = 30;
        @Override public void run() {
            String json = get(kPath(code, bars));
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ " + code + " K线 (最近" + items.size() + "条) ━━━" + RESET);
            for (String item : items) {
                String d = attr(item, "date"), o = attr(item, "open"), h = attr(item, "high");
                String l = attr(item, "low"), c = attr(item, "close"), v = attr(item, "volume");
                String ch = !o.isEmpty() ? fmtChg(c, o) : "";
                println("  " + d + "  O:" + pad(o,8) + " H:" + pad(h,8) + " L:" + pad(l,8) + " C:" + pad(c,8) + ch + (!v.isEmpty() ? "  Vol:" + v : ""));
            }
        }
    }
