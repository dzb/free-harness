package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "latest", description = "获取最新诊断结果")
public final class CmdLatest extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @Override public void run() {
        String json = get("/analysis/" + code + "/latest");
        if (json == null) return;
        if (json.contains("\"error\"")) { err(json); return; }
        println(BOLD + "━━━ " + code + " 最新诊断 ━━━" + RESET);
        println("日期:   " + attr(json, "date") + "  风格: " + attr(json, "style"));
        String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
        String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
        println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%");
        String reason = attr(json, "reasoning");
        if (!reason.isEmpty()) { println(BOLD + "推理:" + RESET); printWrapped(reason, 80, "  "); }
    }
}