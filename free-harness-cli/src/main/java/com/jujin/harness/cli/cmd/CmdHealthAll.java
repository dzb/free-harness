package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "health-all", description = "系统综合健康状态")
public final class CmdHealthAll extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/health/all");
        if (json == null) { println(RED + "服务不可用" + RESET); return; }
        println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
        var checks = extractArray(json, "checks");
        if (!checks.isEmpty()) {
            for (String c : checks) {
                String name = extractStr(c, "name");
                String status = extractStr(c, "status");
                String color = "ok".equals(status) ? GREEN : status.contains("DOWN") ? RED : YELLOW;
                String detail = extractStr(c, "detail");
                println("  " + color + name + ": " + status + RESET + (!detail.isEmpty() ? "  " + detail : ""));
            }
        } else {
            for (var entry : extractFields(json).entrySet())
                println("  " + entry.getKey() + ": " + entry.getValue());
        }
    }
}