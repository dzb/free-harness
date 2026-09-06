package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "quote", aliases = "q", description = "实时行情（自动识别 CN/US/HK）")
public final class CmdQuote extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @Override public void run() {
        String json = get(qPath(code));
        if (json == null) return;
        if (json.contains("\"error\"")) { err(json); return; }
        String name = attr(json, "name"), c = attr(json, "code"), m = attr(json, "market");
        println(GREEN + BOLD + "━━━ " + name + " (" + c + ") [" + m + "]" + RESET);
        println("现价:   " + attr(json, "curPrice") + "  昨收: " + attr(json, "lastClose"));
        println("最高:   " + attr(json, "high") + "  最低: " + attr(json, "low"));
        if (!attr(json, "pe").isEmpty()) println("PE:     " + attr(json, "pe") + "  PB: " + attr(json, "pb"));
        if (!attr(json, "peTtm").isEmpty()) println("PE(TTM): " + attr(json, "peTtm"));
        if (!attr(json, "marketCap").isEmpty()) println("市值:   " + fmtCap(attr(json, "marketCap")));
        if (!attr(json, "changePct").isEmpty()) println("涨跌:   " + attr(json, "changePct") + "%");
        if (!attr(json, "volume").isEmpty()) println("成交量: " + attr(json, "volume"));
        if (!attr(json, "high52w").isEmpty()) println("52周高: " + attr(json, "high52w") + "  52周低: " + attr(json, "low52w"));
    }
}