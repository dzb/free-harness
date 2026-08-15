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
        @Command(name = "execute", aliases = "x", description = "执行交易")
public final class CmdPortfolioExecute extends CliSupport implements Runnable {
            @CommandLine.Option(names = {"-c", "--code"}, description = "股票代码", required = true)
            String code;
            @CommandLine.Option(names = {"-d", "--decision"}, description = "BUY/HOLD/SELL", required = true)
            String decision;
            @CommandLine.Option(names = {"--conf"}, description = "置信度 0-100")
            String confidence;
            @CommandLine.Option(names = {"--pos"}, description = "仓位百分比")
            String position;
            @CommandLine.Option(names = {"-m", "--mode"}, description = "full/medium/light")
            String mode;
            @Override public void run() {
                String q = "?code=" + encode(code) + "&decision=" + encode(decision);
                if (confidence != null) q += "&confidence=" + confidence;
                if (position != null) q += "&position=" + position;
                if (mode != null) q += "&mode=" + mode;
                String json = get("/portfolio/execute" + q, "POST");
                if (json == null) return;
                if (json.contains("\"error\"")) { err(json); return; }
                println(GREEN + "交易执行: " + attr(json, "decision") + " " + encode(code)
                    + "  仓位:" + attr(json, "position") + "%  置信度:" + attr(json, "confidence") + "%" + RESET);
                printWrapped(attr(json, "reasoning"), 80, "  ");
            }
        }
