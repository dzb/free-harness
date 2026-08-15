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
        @Command(name = "reflect", aliases = "r", description = "触发反思")
public final class CmdMemoryReflect extends CliSupport implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @CommandLine.Option(names = {"-m", "--market"}, description = "市场 CN/US/HK")
            String market;
            @Override public void run() {
                String q = market != null ? "?market=" + market : "";
                String json = get("/memory/" + code + "/reflect" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "反思完成: " + attr(json, "rawReturn") + "  α:" + attr(json, "alphaReturn") + RESET);
                println("反思内容:");
                printWrapped(attr(json, "reflection"), 80, "  ");
            }
        }
