package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



    @Command(name = "history", aliases = "hist", description = "诊股历史",
             subcommands = {CmdHistoryRange.class})
public final class CmdHistory extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
    int limit = 10;
    @Override public void run() {
        String json = get("/analysis/" + code + "/history?limit=" + limit);
        if (json == null) return;
        // Endpoint returns {code, style, total, history:[...]}
        var entries = extractArray(json, "history");
        if (entries.isEmpty()) { println(YELLOW + "无历史记录" + RESET); return; }
        println(CYAN + BOLD + "━━━ " + code + " 诊股历史 ━━━" + RESET);
        for (String e : entries) {
            String d = extractStr(e, "date"), dec = extractStr(e, "decision");
            String conf = extractStr(e, "confidence"), pos = extractStr(e, "position");
            String color = decisionColor(dec);
            println("  " + d + "  " + color + dec + RESET + "  " + conf + "%  " + pos + "%");
        }
    }

}