package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "freshness", aliases = "f", description = "数据新鲜度")
public final class CmdDataFreshness extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码")
        String code;
        @Override public void run() {
            String q = code != null ? "?code=" + code : "";
            String json = get("/data/freshness" + q);
            if (json == null) return;
            var items = extractArray(json, null);
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(BOLD + "━━━ 数据新鲜度 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "code") + "  " + extractStr(item, "name")
                    + "  最新: " + extractStr(item, "latestDate") + "  " + extractStr(item, "status"));
        }
    }