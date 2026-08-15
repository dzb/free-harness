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
        @Command(name = "guidance-answer", aliases = "ga", description = "回答引导问题")
public final class CmdProfileGuidanceAnswer extends CliSupport implements Runnable {
            @CommandLine.Parameters(paramLabel = "ANSWER") String answer;
            @CommandLine.Option(names = {"-s", "--session"}, description = "会话 ID", required = true)
            String sessionId;
            @Override public void run() {
                String json = get("/profile/guidance/answer?sessionId=" + encode(sessionId) + "&answer=" + encode(answer), "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                String nextQ = attr(json, "question");
                String done = attr(json, "done");
                if ("true".equals(done)) {
                    println(GREEN + "引导完成!" + RESET);
                    println("风格: " + attr(json, "style") + "  风险: " + attr(json, "riskLevel"));
                } else {
                    println("下一问题: " + nextQ);
                }
            }
        }
