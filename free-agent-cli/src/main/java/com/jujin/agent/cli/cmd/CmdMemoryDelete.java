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
        @Command(name = "delete", aliases = "d", description = "删除记忆条目")
public final class CmdMemoryDelete extends CliSupport implements Runnable {
            @CommandLine.Parameters(paramLabel = "CODE") String code;
            @Override public void run() {
                String json = get("/memory/" + code, "DELETE");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "已删除: " + code + RESET);
            }
        }
