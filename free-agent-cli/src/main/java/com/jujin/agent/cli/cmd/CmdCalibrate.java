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
    @Command(name = "calibrate", aliases = "cal", description = "校准因子权重（网格搜索+自动保存）")
public final class CmdCalibrate extends CliSupport implements Runnable {
        @CommandLine.Option(names = {"--strategy"}, description = "策略: value/momentum/garp (默认 momentum)")
        String strategy = "momentum";
        @CommandLine.Option(names = {"--steps"}, description = "网格步数 (默认 1, 约7个候选)")
        int steps = 1;
        @CommandLine.Option(names = {"--train-start"}, description = "训练集开始 YYYY-MM-DD")
        String trainStart;
        @CommandLine.Option(names = {"--train-end"},   description = "训练集结束 YYYY-MM-DD")
        String trainEnd;
        @CommandLine.Option(names = {"--test-start"},  description = "测试集开始 YYYY-MM-DD")
        String testStart;
        @CommandLine.Option(names = {"--test-end"},    description = "测试集结束 YYYY-MM-DD")
        String testEnd;
        @Override public void run() {
            String q = "?strategy=" + strategy + "&steps=" + steps;
            if (trainStart != null) q += "&trainStart=" + trainStart;
            if (trainEnd   != null) q += "&trainEnd=" + trainEnd;
            if (testStart  != null) q += "&testStart=" + testStart;
            if (testEnd    != null) q += "&testEnd=" + testEnd;
            println("校准 " + strategy + " (steps=" + steps + ") ...");
            String json = get("/batch/calibrate" + q, "POST");
            if (json == null) return;
            println(GREEN + "━━━ 校准完成" + RESET);
            println("候选数:    " + extractStr(json, "candidates"));
            println("基准:      " + extractStr(json, "benchmark"));
            println("最优权重:  " + extractStr(json, "bestWeights"));
            println("最优夏普:  " + extractStr(json, "bestSharpe"));
            println("校准评分:  " + extractStr(json, "bestScore"));
            println("过拟合:    " + extractStr(json, "overfit"));
            println("自动保存:  " + extractStr(json, "autoSaved"));
            println("训练:      " + extractStr(json, "trainStart") + " ~ " + extractStr(json, "trainEnd"));
            println("测试:      " + extractStr(json, "testStart") + " ~ " + extractStr(json, "testEnd"));
        }
    }
