package com.jujin.harness.cli.cmd;

import com.jujin.harness.cli.CliSupport;
import picocli.CommandLine.Command;
import picocli.CommandLine;



@Command(name = "report", description = "诊断报告（完整版 HTML）")
public final class CmdReport extends CliSupport implements Runnable {
    @CommandLine.Parameters(paramLabel = "CODE") String code;
    @CommandLine.Option(names = {"-o", "--out"}, description = "写入 HTML 文件（默认打印到终端）")
    String out;
    @Override public void run() {
        // Route returns {"html":"<!DOCTYPE html>..."} — a rendered report, not fields.
        String json = get("/analysis/" + code + "/report");
        if (json == null) return;
        String html = attr(json, "html");
        if (html.isEmpty()) { err(json); return; }
        if (out != null && !out.isBlank()) {
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(out), html,
                    java.nio.charset.StandardCharsets.UTF_8);
                println(GREEN + "报告已写入 " + out + RESET);
            } catch (java.io.IOException e) {
                println(RED + "写入失败: " + e.getMessage() + RESET);
            }
        } else {
            println(html);
        }
    }
}
