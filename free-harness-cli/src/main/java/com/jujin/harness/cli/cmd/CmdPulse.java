package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "pulse", description = "市场脉动")
public final class CmdPulse extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @Override public void run() {
        String json = get("/pulse/" + code);
        if (json == null) return;
        println(BOLD + "━━━ " + code + " 脉动 ━━━" + RESET);
        println("行情:   " + attr(json, "quote").trim().replace("\\n", "\n        "));
        String ld = rawAttr(json, "lastDiagnosis");
        if (!ld.isEmpty()) {
            String dec = between(ld, "\"decision\":\"", "\"");
            String conf = between(ld, "\"confidence\":", ",");
            println("上次:   " + (dec.isEmpty() ? "—" : dec + "  " + conf.strip() + "%"));
        }
    }
}