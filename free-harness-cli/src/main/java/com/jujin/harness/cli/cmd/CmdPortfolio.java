package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



    @Command(name = "portfolio", aliases = "pf", description = "虚拟持仓",
             subcommands = {CmdPortfolioExecute.class})
public final class CmdPortfolio extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/portfolio");
        if (json == null) return;
        println(BOLD + "━━━ 虚拟持仓 ━━━" + RESET);
        println("现金:   " + extractStr(json, "cash"));
        println("收益:   " + extractStr(json, "pnl") + "  " + extractStr(json, "pnlPct"));
        String holdingsStr = extractArrayStr(json, "holdings");
        if (!holdingsStr.isEmpty()) {
            println(BOLD + "持仓:" + RESET);
            for (String h : holdingsStr.split("\\},\\{")) {
                String c = between(h, "\"code\":\"", "\"");
                String n = between(h, "\"name\":\"", "\"");
                String s = between(h, "\"shares\":", ",");
                if (!c.isEmpty()) println("  " + c + "  " + n + "  " + s + "股");
            }
        }
    }

}