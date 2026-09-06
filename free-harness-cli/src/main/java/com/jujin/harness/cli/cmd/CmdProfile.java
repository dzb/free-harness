package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



    @Command(name = "profile", description = "用户画像管理",
             subcommands = {CmdProfileGet.class, CmdProfileUpdate.class,
                            CmdProfileGuidanceStart.class, CmdProfileGuidanceAnswer.class,
                            CmdProfileGuidanceConfirm.class})
public final class CmdProfile extends CliSupport implements Runnable {
    @Override public void run() { CommandLine.usage(this, System.out); }





}