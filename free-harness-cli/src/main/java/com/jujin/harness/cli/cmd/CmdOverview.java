package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "overview", description = "自选概览（含实时行情）")
public final class CmdOverview extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "MARKET") String market;
    @Override public void run() {
        String json = get("/watchlist/overview/" + market);
        if (json == null) return;
        var stocks = extractArray(json, "stocks");
        if (stocks.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
        println(CYAN + BOLD + "━━━ " + market + " 概览 ━━━" + RESET);
        for (String s : stocks) {
            String c = extractStr(s, "code"), n = extractStr(s, "name");
            String p = extractStr(s, "price"), ch = extractStr(s, "changePct");
            String pe = extractStr(s, "pe"), dec = extractStr(s, "lastDecision");
            String color = ch.startsWith("-") ? "" : GREEN;
            println("  " + c + "  " + n + "  " + (!p.isEmpty() ? p : "") + color + (!ch.isEmpty() ? " " + ch : "") + RESET + (!dec.isEmpty() ? " " + dec : ""));
        }
    }
}