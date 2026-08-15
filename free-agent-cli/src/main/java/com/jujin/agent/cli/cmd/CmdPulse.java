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
    @Command(name = "pulse", description = "市场脉动")
public final class CmdPulse extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @Override public void run() {
            String json = get("/pulse/" + code);
            if (json == null) return;
            println(BOLD + "━━━ " + code + " 脉动 ━━━" + RESET);
            println("行情:   " + attr(json, "quote").trim().replace("\\n", "\n        "));
            String ld = rawAttr(json, "lastDiagnosis");
            if (!ld.isEmpty()) {
                String dec = between(ld, "\"decision\":\"", "\"");
                String conf = between(ld, "\"confidence\":", ",");
                println("上次:   " + (dec.isEmpty() ? "—" : dec + "  " + conf.strip() + "%"));
            }
        }
    }
