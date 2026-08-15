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
        @Command(name = "guidance-start", aliases = "gs", description = "开始画像引导")
public final class CmdProfileGuidanceStart extends CliSupport implements Runnable {
            @Override public void run() {
                String json = get("/profile/guidance/start", "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(BOLD + "━━━ 画像引导 ━━━" + RESET);
                println("问题: " + attr(json, "question"));
                println("会话: " + attr(json, "sessionId"));
            }
        }
