package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "get", aliases = "g", description = "查看当前画像")
public final class CmdProfileGet extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/profile");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(BOLD + "━━━ 用户画像 ━━━" + RESET);
            println("风格:     " + attr(json, "style"));
            println("名称:     " + attr(json, "name"));
            println("风险等级: " + attr(json, "riskLevel"));
            String desc = attr(json, "description");
            if (!desc.isEmpty()) { println("描述:"); printWrapped(desc, 80, "  "); }
        }
    }