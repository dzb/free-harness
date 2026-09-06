package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "acc", aliases = "acceleration", description = "板块加速度（动量排序）")
public final class CmdSectorAcceleration extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"-l", "--limit"}, description = "条数 (默认 10)")
        int limit = 10;
        @Override public void run() {
            String json = get("/sectors/acceleration?limit=" + limit);
            if (json == null) return;
            var items = extractArray(json, "sectors");
            if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
            println(CYAN + BOLD + "━━━ 板块加速度 ━━━" + RESET);
            for (String item : items)
                println("  " + extractStr(item, "name") + "  加速度: " + extractStr(item, "acceleration")
                    + "  趋势: " + extractStr(item, "trend"));
        }
    }