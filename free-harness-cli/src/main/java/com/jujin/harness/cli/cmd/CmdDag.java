package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "dag", description = "DAG 拓扑 (PlantUML)")
public final class CmdDag extends CliSupport implements Runnable {
    @Override public void run() {
        // /api/dag returns text/plain PlantUML for the whole graph —
        // modes (light/full) are distinguished by the gateway `when` conditions.
        String puml = get("/dag");
        if (puml == null) return;
        println(CYAN + "━━━ 诊股 DAG (light/full) ━━━" + RESET);
        println(puml);
    }
}
