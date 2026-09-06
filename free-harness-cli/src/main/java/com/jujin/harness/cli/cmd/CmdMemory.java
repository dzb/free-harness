package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



    @Command(name = "memory", aliases = "mem", description = "记忆与反思管理",
             subcommands = {CmdMemoryList.class, CmdMemoryShow.class, CmdMemoryReflect.class, CmdMemoryDelete.class})
public final class CmdMemory extends CliSupport implements Runnable {
    @Override public void run() { CommandLine.usage(this, System.out); }




}