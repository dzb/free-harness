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
        @Command(name = "guidance-confirm", aliases = "gc", description = "确认画像")
public final class CmdProfileGuidanceConfirm extends CliSupport implements Runnable {
            @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
            String sessionId;
            @Override public void run() {
                String json = get("/profile/guidance/confirm?sessionId=" + encode(sessionId), "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "画像已确认: " + attr(json, "style") + " / " + attr(json, "name") + RESET);
            }
        }
