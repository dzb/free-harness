package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "guidance-start", aliases = "gs", description = "开始画像引导")
public final class CmdProfileGuidanceStart extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/profile/guidance/start", "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 画像引导 ━━━" + RESET);
            println("问题: " + attr(json, "question"));
            println("会话: " + attr(json, "sessionId"));
        }
    }