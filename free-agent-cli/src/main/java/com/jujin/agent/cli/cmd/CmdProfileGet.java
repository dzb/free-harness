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
        @Command(name = "get", aliases = "g", description = "查看当前画像")
public final class CmdProfileGet extends CliSupport implements Runnable {
            @Override public void run() {
                String json = get("/profile");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 用户画像 ━━━" + RESET);
                println("风格:     " + attr(json, "style"));
                println("名称:     " + attr(json, "name"));
                println("风险等级: " + attr(json, "riskLevel"));
                String desc = attr(json, "description");
                if (!desc.isEmpty()) { println("描述:"); printWrapped(desc, 80, "  "); }
            }
        }
