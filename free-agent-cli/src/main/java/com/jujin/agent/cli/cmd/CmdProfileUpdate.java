package com.jujin.agent.cli.cmd;

import com.jujin.agent.cli.CliSupport;
import picocli.CommandLine;
import picocli.CommandLine.Command;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
        @Command(name = "update", aliases = "u", description = "更新画像")
public final class CmdProfileUpdate extends CliSupport implements Runnable {
            @CommandLine.Option(names = {"-s", "--style"}, description = "momentum/value/garp/quant")
            String style;
            @CommandLine.Option(names = {"-n", "--name"}, description = "显示名称")
            String name;
            @CommandLine.Option(names = {"-r", "--risk"}, description = "风险等级 low/medium/high")
            String risk;
            @Override public void run() {
                String q = "";
                if (style != null) q += "style=" + style;
                if (name != null) q += (q.isEmpty() ? "" : "&") + "name=" + encode(name);
                if (risk != null) q += (q.isEmpty() ? "" : "&") + "riskLevel=" + risk;
                if (q.isEmpty()) { println(YELLOW + "至少指定一个更新项" + RESET); return; }
                String json = get("/profile?" + q, "PUT");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "画像已更新: " + attr(json, "style") + " / " + attr(json, "name") + RESET);
            }
        }
