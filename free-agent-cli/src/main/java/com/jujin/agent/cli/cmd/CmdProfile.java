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
    @Command(name = "profile", description = "用户画像管理",
             subcommands = {CmdProfileGet.class, CmdProfileUpdate.class,
                            CmdProfileGuidanceStart.class, CmdProfileGuidanceAnswer.class,
                            CmdProfileGuidanceConfirm.class})
public final class CmdProfile extends CliSupport implements Runnable {
        @Override public void run() { CommandLine.usage(this, System.out); }





    }
