package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "datafeed", aliases = "df", description = "DataFeed 适配器状态")
public final class CmdDataFeed extends CliSupport implements Runnable {
    @CommandLine.Option(names = {"-d", "--detail"}, description = "显示逐适配器健康状态")
    boolean detail;
    @Override public void run() {
        String path = detail ? "/datafeed?detail=adapters" : "/datafeed";
        String json = get(path);
        if (json == null) return;
        println(BOLD + "━━━ DataFeed ━━━" + RESET);
        println("适配器数: " + extractStr(json, "adapterCount"));
        println("数据项:   " + extractStr(json, "lastItemCount"));
        if (detail) {
            var adapters = extractArray(json, "adapters");
            if (!adapters.isEmpty()) {
                println(BOLD + "适配器详情:" + RESET);
                for (String a : adapters) {
                    String name = extractStr(a, "name");
                    String status = extractStr(a, "status");
                    String color = "DOWN".equals(status) ? RED : "ok".equals(status) ? GREEN : YELLOW;
                    println("  " + color + name + " [" + status + "]" + RESET);
                }
            }
        }
    }
}