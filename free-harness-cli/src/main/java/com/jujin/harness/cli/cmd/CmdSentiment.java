package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "sentiment", description = "情绪温度计")
public final class CmdSentiment extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "MARKET") String market;
    @Override public void run() {
        String json = get("/sentiment/" + market);
        if (json == null) return;
        println(BOLD + "━━━ " + market + " 情绪 ━━━" + RESET);
        println("看多:   " + extractStr(json, "bullish") + "  看空: " + extractStr(json, "bearish"));
        println("中性:   " + extractStr(json, "neutral") + "  温度: " + extractStr(json, "temperature"));
    }
}