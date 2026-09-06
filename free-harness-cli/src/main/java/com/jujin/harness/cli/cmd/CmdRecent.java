package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "recent", description = "最近诊断记录")
public final class CmdRecent extends CliSupport implements Runnable {
    @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
    int limit = 10;
    @Override public void run() {
        String json = get("/analysis/latest?limit=" + limit);
        if (json == null) return;
        var entries = extractArray(json, null);
        if (entries.isEmpty()) { println(YELLOW + "无诊断记录" + RESET); return; }
        println(CYAN + BOLD + "━━━ 最近诊断 (" + entries.size() + ") ━━━" + RESET);
        for (String e : entries) {
            String c = extractStr(e, "code"), d = extractStr(e, "date");
            String dec = extractStr(e, "decision"), conf = extractStr(e, "confidence");
            String color = dec.contains("SELL") ? RED : dec.contains("BUY") ? GREEN : YELLOW;
            println("  " + c + "  " + d + "  " + color + dec + RESET + "  " + conf + "%");
        }
    }
}