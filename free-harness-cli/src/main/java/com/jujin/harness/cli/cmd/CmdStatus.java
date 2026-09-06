package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "status", description = "服务状态（综合）")
public final class CmdStatus extends CliSupport implements Runnable {
    @CommandLine.Option(names = {"-a", "--all"}, description = "显示完整系统健康状态")
    boolean all;
    @Override public void run() {
        if (all) {
            String json = get("/health/all");
            if (json == null) { println(RED + "服务不可用" + RESET); return; }
            println(BOLD + "━━━ 系统综合健康 ━━━" + RESET);
            var checks = extractArray(json, "checks");
            if (!checks.isEmpty()) {
                for (String c : checks) {
                    String name = extractStr(c, "name");
                    String status = extractStr(c, "status");
                    String color = "ok".equals(status) ? GREEN : RED;
                    println("  " + color + name + ": " + status + RESET);
                }
            } else {
                for (var entry : extractFields(json).entrySet())
                    println("  " + entry.getKey() + ": " + entry.getValue());
            }
            return;
        }
        String json = get("/analysis/health", "GET", 5000);
        if (json == null) { println(RED + "服务不可用" + RESET); return; }
        String analysis = attr(json, "analysis"), llm = attr(json, "llm");
        println(BOLD + "━━━ 服务状态 ━━━" + RESET);
        println("分析引擎: " + ("ready".equals(analysis) ? GREEN : RED) + analysis + RESET);
        println("LLM:      " + llm);
    }
}