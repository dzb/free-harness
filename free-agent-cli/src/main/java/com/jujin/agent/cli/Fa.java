package com.jujin.agent.cli;

import com.jujin.agent.cli.cmd.*;
import java.io.PrintStream;
import picocli.CommandLine.Command;
import picocli.CommandLine;


/**
 * Freeway Agent CLI 根命令 — 子命令模块化拆分到 {@code cmd/} 子包，
 * 共享工具在 {@link CliSupport}。
 */
@Command(name = "fa", version = "0.0.11",
         description = "Freeway Agent CLI — multi-market stock analysis",
         subcommands = {
             CmdDiagnose.class, CmdQuote.class, CmdKLine.class,
             CmdIndicator.class, CmdSearch.class, CmdWatchlist.class,
             CmdPortfolio.class, CmdOverview.class, CmdScreen.class, CmdBacktest.class,
             CmdCompare.class, CmdSentiment.class, CmdAlerts.class,
             CmdCollect.class, CmdPulse.class, CmdDag.class,
             CmdDataFeed.class, CmdStatus.class, CmdMetrics.class,
             CmdMemory.class, CmdHistory.class, CmdReRun.class,
             CmdSector.class, CmdTrend.class, CmdReport.class,
             CmdBatch.class, CmdLatest.class, CmdHealthAll.class,
             CmdAnalysisStats.class, CmdRecent.class,
             CmdProfile.class, CmdData.class,
             CmdCalibrate.class, CmdWeights.class,
             CommandLine.HelpCommand.class
         },
         mixinStandardHelpOptions = true)
public final class Fa implements Runnable {

    @CommandLine.Option(names = {"--json"}, description = "Output raw JSON instead of formatted text")
    boolean jsonOutput;

    @Override public void run() { CommandLine.usage(this, System.out); }

    public static void main(String[] args) {
        try { System.setOut(new PrintStream(System.out, true, "UTF-8")); } catch (Exception e) {}
        int exitCode = new CommandLine(new Fa()).execute(args);
        System.exit(exitCode);
    }
}
