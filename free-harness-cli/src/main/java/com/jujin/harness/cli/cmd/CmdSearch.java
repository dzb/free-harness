package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "search", aliases = "s", description = "搜索股票")
public final class CmdSearch extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "QUERY") String query;
    @CommandLine.Option(names = {"-l", "--limit"}, description = "最大结果数 (默认 10)")
    int limit = 10;
    @Override public void run() {
        String json = get("/search?q=" + encode(query) + "&limit=" + limit);
        if (json == null) return;
        var results = extractArray(json, "results");
        if (results.isEmpty()) { println(YELLOW + "无匹配结果" + RESET); return; }
        println(CYAN + BOLD + "━━━ 搜索结果: " + extractStr(json, "count") + " 条 ━━━" + RESET);
        for (String r : results)
            println("  " + extractStr(r, "code") + "  " + extractStr(r, "name") + "  [" + extractStr(r, "market") + "]");
    }
}