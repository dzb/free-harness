package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



    @Command(name = "data", description = "数据统计信息",
             subcommands = {CmdDataStats.class, CmdDataFreshness.class})
public final class CmdData extends CliSupport implements Runnable {
    @Override public void run() { CommandLine.usage(this, System.out); }


}