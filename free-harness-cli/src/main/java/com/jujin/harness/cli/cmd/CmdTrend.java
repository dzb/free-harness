package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "trend", description = "诊断趋势")
public final class CmdTrend extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @Override public void run() {
        String json = get("/analysis/" + code + "/trend");
        if (json == null) return;
        if (json.contains("\"error\"")) { err(json); return; }
        println(BOLD + "━━━ " + code + " 诊断趋势 ━━━" + RESET);
        println("股票:     " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
        println("覆盖期:   " + attr(json, "period") + "  诊断次数: " + attr(json, "count"));
        String dir = attr(json, "direction");
        if (!dir.isEmpty()) println("趋势方向: " + dir);
        println("最近决策: " + attr(json, "latestDecision") + "  置信度: " + attr(json, "latestConfidence") + "%");
        String acc = attr(json, "accuracy");
        if (!acc.isEmpty()) println("历史准确率: " + acc);
        String summary = attr(json, "summary");
        if (!summary.isEmpty()) { println(BOLD + "趋势摘要:" + RESET); printWrapped(summary, 80, "  "); }
    }
}