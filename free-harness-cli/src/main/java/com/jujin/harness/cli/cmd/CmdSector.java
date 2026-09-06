package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



    @Command(name = "sector", description = "板块/行业数据",
             subcommands = {CmdSectorTrend.class, CmdSectorAcceleration.class})
public final class CmdSector extends CliSupport implements Runnable {
    @Override public void run() { CommandLine.usage(this, System.out); }


}