package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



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