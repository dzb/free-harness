package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "metrics", description = "系统指标")
public final class CmdMetrics extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/metrics");
        if (json == null) return;
        println(BOLD + "━━━ 系统指标 ━━━" + RESET);
        println("诊股次数: " + extractStr(json, "analysis_count"));
        println("LLM:      " + extractStr(json, "llm"));
        println("辩论轮次: " + extractStr(json, "debate_rounds") + "  风险轮次: " + extractStr(json, "risk_rounds"));
    }
}