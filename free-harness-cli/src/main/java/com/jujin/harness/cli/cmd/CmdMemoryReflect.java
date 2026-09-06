package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "reflect", aliases = "r", description = "触发反思")
public final class CmdMemoryReflect extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK")
        String market;
        @Override public void run() {
            String q = market != null ? "?market=" + market : "";
            String json = get("/memory/" + code + "/reflect" + q, "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + "反思完成: " + attr(json, "rawReturn") + "  α:" + attr(json, "alphaReturn") + RESET);
            println("反思内容:");
            printWrapped(attr(json, "reflection"), 80, "  ");
        }
    }