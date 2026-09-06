package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "rerun", description = "重新诊股")
public final class CmdReRun extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
    String mode;
    @Override public void run() {
        String q = mode != null ? "?mode=" + mode : "";
        String json = get("/analysis/" + code + "/rerun" + q, "POST");
        if (json == null) return;
        if (json.contains("\"error\"")) { err(json); return; }
        println(GREEN + "重新诊股完成: " + attr(json, "rerun") + " → " + attr(json, "decision")
            + "  " + attr(json, "confidence") + "%  仓位:" + attr(json, "position") + "%" + RESET);
    }
}