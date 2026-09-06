package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "screen", description = "A 股选股信号")
public final class CmdScreen extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/screen");
        if (json == null) return;
        var items = extractArray(json, null);
        if (items.isEmpty()) { println(YELLOW + "无信号" + RESET); return; }
        println(CYAN + BOLD + "━━━ 选股信号 ━━━" + RESET);
        for (String item : items)
            println("  " + extractStr(item, "code") + "  " + extractStr(item, "screenerName")
                + "  得分: " + extractStr(item, "score") + "  " + extractStr(item, "reason"));
    }
}