package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "show", aliases = "s", description = "查看单条记忆")
public final class CmdMemoryShow extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/memory/" + code);
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + BOLD + "━━━ 记忆: " + attr(json, "ticker") + " ━━━" + RESET);
            println("日期:     " + attr(json, "date"));
            println("决策:     " + attr(json, "decision") + "  置信度: " + attr(json, "confidence") + "%  仓位: " + attr(json, "position") + "%");
            String pending = attr(json, "pending");
            if ("true".equals(pending)) println(YELLOW + "状态:     待反思中" + RESET);
            String rr = attr(json, "rawReturn");
            if (!rr.isEmpty()) println("收益:     " + rr + "  α收益: " + attr(json, "alphaReturn") + "  持有: " + attr(json, "holdingDays") + "天");
            String rfl = attr(json, "reflection");
            if (!rfl.isEmpty()) {
                println(BOLD + "反思:" + RESET);
                printWrapped(rfl, 80, "  ");
            }
            println(BOLD + "推理:" + RESET);
            printWrapped(attr(json, "reasoning"), 80, "  ");
        }
    }