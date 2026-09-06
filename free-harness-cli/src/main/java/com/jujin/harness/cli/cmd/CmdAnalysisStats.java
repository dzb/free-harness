package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "stats", description = "分析引擎统计")
public final class CmdAnalysisStats extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/analysis/stats");
        if (json == null) return;
        println(BOLD + "━━━ 分析引擎统计 ━━━" + RESET);
        println("总诊断次数: " + extractStr(json, "totalDiagnoses"));
        println("总股票数:   " + extractStr(json, "totalStocks"));
        println("最新诊断:   " + extractStr(json, "latestDate"));
        var decisions = extractArray(json, "decisions");
        if (!decisions.isEmpty()) {
            println(BOLD + "决策分布:" + RESET);
            for (String d : decisions)
                println("  " + extractStr(d, "decision") + ": " + extractStr(d, "count"));
        }
    }
}