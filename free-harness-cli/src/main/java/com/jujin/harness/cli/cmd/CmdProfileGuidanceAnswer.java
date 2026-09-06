package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "guidance-answer", aliases = "ga", description = "回答引导问题")
public final class CmdProfileGuidanceAnswer extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "ANSWER") String answer;
        @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
        String sessionId;
        @Override public void run() {
            String json = get("/profile/guidance/answer?sessionId=" + encode(sessionId) + "&answer=" + encode(answer), "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            String nextQ = attr(json, "question");
            String done = attr(json, "done");
            if ("true".equals(done)) {
                println(GREEN + "引导完成!" + RESET);
                println("风格: " + attr(json, "style") + "  风险: " + attr(json, "riskLevel"));
            } else {
                println("下一问题: " + nextQ);
            }
        }
    }