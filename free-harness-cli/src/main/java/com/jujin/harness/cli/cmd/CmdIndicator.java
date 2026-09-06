package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "indicator", aliases = "i", description = "技术指标")
public final class CmdIndicator extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-n", "--name"}, description = "macd/rsi/kdj/boll/ma", required = true)
    String name;
    @CommandLine.Option(names = {"-b", "--bars"}, description = "周期 (默认 120)")
    int bars = 120;
    @Override public void run() {
        String json = get(indPath(code, name, bars));
        if (json == null) return;
        var items = extractArray(json, "data");
        if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
        println(CYAN + BOLD + "━━━ " + code + " " + name.toUpperCase() + " ━━━" + RESET);
        for (String item : items.subList(Math.max(0, items.size()-15), items.size())) {
            String d = attr(item, "date");
            var sb = new StringBuilder("  ").append(d);
            for (var entry : extractFields(item).entrySet())
                if (!entry.getKey().equals("date"))
                    sb.append("  ").append(entry.getKey()).append("=").append(entry.getValue());
            println(sb.toString());
        }
    }
}