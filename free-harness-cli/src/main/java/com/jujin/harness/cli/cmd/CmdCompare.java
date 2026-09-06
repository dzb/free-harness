package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import java.util.List;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "compare", description = "多股对比")
public final class CmdCompare extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODES", arity = "2..", description = "至少 2 只股票代码")
    List<String> codes;
    @Override public void run() {
        String q = "?codes=" + String.join(",", codes);
        String json = get("/compare" + q);
        if (json == null) return;
        var stocks = extractArray(json, "stocks");
        if (stocks.isEmpty()) return;
        println(CYAN + BOLD + "━━━ 对比 ━━━" + RESET);
        for (String s : stocks) {
            String c = extractStr(s, "code"), dec = extractStr(s, "decision");
            String conf = extractStr(s, "confidence"), pos = extractStr(s, "position");
            String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
            println("  " + c + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
        }
    }
}