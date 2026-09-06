package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;



@Command(name = "dag", description = "DAG 拓扑")
public final class CmdDag extends CliSupport implements Runnable {
    @Override public void run() {
        String json = get("/dag");
        if (json == null) return;
        println(CYAN + "light:  " + attr(json, "light") + RESET);
        println(YELLOW + "medium: " + attr(json, "medium") + RESET);
        println(RED + "full:   " + attr(json, "full") + RESET);
    }
}