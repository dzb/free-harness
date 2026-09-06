package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "guidance-confirm", aliases = "gc", description = "确认画像")
public final class CmdProfileGuidanceConfirm extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
        String sessionId;
        @Override public void run() {
            String json = get("/profile/guidance/confirm?sessionId=" + encode(sessionId), "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + "画像已确认: " + attr(json, "style") + " / " + attr(json, "name") + RESET);
        }
    }