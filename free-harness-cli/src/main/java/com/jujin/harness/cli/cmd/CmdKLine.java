package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "kline", aliases = "k", description = "K 线数据")
public final class CmdKLine extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-b", "--bars"}, description = "条数 (默认 30)")
    int bars = 30;
    @Override public void run() {
        String json = get(kPath(code, bars));
        if (json == null) return;
        var items = extractArray(json, null);
        if (items.isEmpty()) { println(YELLOW + "无数据" + RESET); return; }
        println(CYAN + BOLD + "━━━ " + code + " K线 (最近" + items.size() + "条) ━━━" + RESET);
        for (String item : items) {
            String d = attr(item, "date"), o = attr(item, "open"), h = attr(item, "high");
            String l = attr(item, "low"), c = attr(item, "close"), v = attr(item, "volume");
            String ch = !o.isEmpty() ? fmtChg(c, o) : "";
            println("  " + d + "  O:" + pad(o,8) + " H:" + pad(h,8) + " L:" + pad(l,8) + " C:" + pad(c,8) + ch + (!v.isEmpty() ? "  Vol:" + v : ""));
        }
    }
}