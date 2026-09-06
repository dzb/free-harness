package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "trend", aliases = "t", description = "板块趋势")
public final class CmdSectorTrend extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @CommandLine.Option(names = {"-s", "--source"}, description = "数据源 (push2/derived)")
        String source;
        @Override public void run() {
            String q = "?limit=" + limit;
            if (source != null) q += "&source=" + source;
            String json = get("/sectors/trend" + q);
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ 板块趋势 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "name") + "  " + extractStr(item, "changePct")
                    + "%  " + extractStr(item, "turnover"));
        }
    }