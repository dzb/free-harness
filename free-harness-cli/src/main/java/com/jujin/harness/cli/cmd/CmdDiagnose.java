package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "diag", aliases = "d", description = "诊断股票（同步）")
public final class CmdDiagnose extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
    String mode;
    @Override public void run() {
        String json = get(aPath(code, mode));
        if (json == null) return;
        if (json.contains("\"error\"")) { err(json); return; }
        println(BOLD + "━━━ 诊股报告 ━━━" + RESET);
        println("股票:   " + attr(json, "tickerName") + " (" + attr(json, "ticker") + ")");
        println("日期:   " + attr(json, "date"));
        String dec = attr(json, "decision"), conf = attr(json, "confidence"), pos = attr(json, "position");
        String color = dec.contains("SELL") || dec.contains("UNDERWEIGHT") ? RED
            : dec.contains("BUY") || dec.contains("OVERWEIGHT") ? GREEN : YELLOW;
        println("决策:   " + color + BOLD + dec + RESET + "  置信度 " + conf + "%  仓位 " + pos + "%\n");
        printWrapped(attr(json, "reasoning"), 80, "    ");
    }
}