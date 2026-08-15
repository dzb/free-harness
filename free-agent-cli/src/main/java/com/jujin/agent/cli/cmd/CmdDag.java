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
    @Command(name = "dag", description = "DAG 拓扑")
public final class CmdDag extends CliSupport implements Runnable {
        @Override public void run() {
            String json = get("/dag");
            if (json == null) return;
            println(CYAN + "light:  " + attr(json, "light") + RESET);
            println(YELLOW + "medium: " + attr(json, "medium") + RESET);
            println(RED + "full:   " + attr(json, "full") + RESET);
        }
    }
