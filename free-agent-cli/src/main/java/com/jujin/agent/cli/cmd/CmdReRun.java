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
    @Command(name = "rerun", description = "重新诊股")
public final class CmdReRun extends CliSupport implements Runnable {
        @CommandLine.Parameters(paramLabel = "CODE") String code;
        @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
        String mode;
        @Override public void run() {
            String q = mode != null ? "?mode=" + mode : "";
            String json = get("/analysis/" + code + "/rerun" + q, "POST");
            if (json == null) return;
            if (json.contains("\"error\"")) { err(json); return; }
            println(GREEN + "重新诊股完成: " + attr(json, "rerun") + " → " + attr(json, "decision")
                + "  " + attr(json, "confidence") + "%  仓位:" + attr(json, "position") + "%" + RESET);
        }
    }
