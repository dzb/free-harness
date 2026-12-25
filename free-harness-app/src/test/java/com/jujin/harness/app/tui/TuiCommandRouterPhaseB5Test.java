package com.jujin.harness.app.tui;

import com.sun.net.httpserver.HttpServer;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.ParsedLine;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * B5d 补充契约：router 命令全覆盖/别名/未知/quit、缺组 fail-fast、4-token 解析、
 * 分域命令参数委托、TuiMain 结构去 switch、补全来自 router。
 */
class TuiCommandRouterPhaseB5Test {

    private static final List<String> ORDER = List.of(
        "/diag", "/val", "/inv", "/bt", "/search", "/alerts", "/pf",
        "/memory", "/roles", "/metrics", "/health", "/tools", "/trace", "/margin",
        "/north", "/setup", "/key", "/web", "/status", "/theme", "/accounts",
        "/account", "/approvals", "/mode", "/backfill", "/coverage", "/new", "/sessions", "/switch",
        "/attach", "/notices", "/stop", "/help", "/quit");

    private static String strip(String s) {
        // Windows 终端输出 CRLF；断言按 LF 写，统一归一化后再比对。
        return s.replaceAll("\u001b\\[[0-9;]*m", "").replace("\r\n", "\n");
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final String baseUrl;
        final TuiApiClient api;
        final TuiSessionState state = new TuiSessionState();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final org.jline.terminal.Terminal term;
        final TuiChatView chatView;
        final TuiApprovalView approvals;
        final List<String> requests = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        final Map<String, Function<String, Resp>> routes = new LinkedHashMap<>();

        record Resp(int status, String contentType, String body) { }

        Fixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", ex -> {
                String path = ex.getRequestURI().toString();
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                synchronized (requests) {
                    requests.add(ex.getRequestMethod() + " " + path);
                    bodies.add(body);
                }
                Resp resp = new Resp(200, "application/json", "{}");
                for (var e : routes.entrySet()) {
                    if (path.contains(e.getKey())) {
                        resp = e.getValue().apply(body);
                        break;
                    }
                }
                if (resp.contentType() != null) {
                    ex.getResponseHeaders().add("Content-Type", resp.contentType());
                }
                byte[] bytes = resp.body().getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(resp.status(), bytes.length == 0 ? -1 : bytes.length);
                if (bytes.length > 0) ex.getResponseBody().write(bytes);
                ex.close();
            });
            server.start();
            baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            api = new TuiApiClient(baseUrl);
            term = new org.jline.terminal.impl.DumbTerminal("test", "dumb",
                new ByteArrayInputStream(new byte[0]), out, StandardCharsets.UTF_8);
            chatView = new TuiChatView(api, state, (data, t, streamed) -> { });
            approvals = new TuiApprovalView(api, state);
            approvals.setChatView(chatView);
            chatView.setApprovalHandler(approvals::renderApproval);
        }

        TuiCommandRouter router() {
            var chat = new TuiChatCommands(api, state, chatView, approvals);
            var research = new TuiResearchCommands(api, state, chatView, approvals);
            var account = new TuiAccountCommands(api, state, chatView, approvals);
            account.setChat(chat);
            var system = new TuiSystemCommands(api, state, chatView, approvals);
            var settings = new TuiSettingsCommands(api, state, chatView, approvals);
            settings.setSystem(system);
            var data = new TuiDataCommands(api, state, chatView, approvals);
            var program = new TuiProgramCommands(api, state);
            return new TuiCommandRouter(
                List.of(chat, research, account, system, settings, data, program), ORDER);
        }

        void route(TuiCommandRouter router, String line) throws Exception {
            String[] parts = line.split("\\s+", 4);
            router.route(parts[0], parts, term);
            // TuiTerminal.err 等少数路径直接写 writer 不 flush；测试统一冲刷后再断言
            term.writer().flush();
        }

        String output() {
            return strip(out.toString(StandardCharsets.UTF_8));
        }

        @Override public void close() throws Exception {
            term.close();
            server.stop(0);
        }
    }

    @Test
    void routerCoversEverythingAndAliasesDoNotDuplicate() throws Exception {
        try (var f = new Fixture()) {
            var chat = new TuiChatCommands(f.api, f.state, f.chatView, f.approvals);
            var research = new TuiResearchCommands(f.api, f.state, f.chatView, f.approvals);
            var account = new TuiAccountCommands(f.api, f.state, f.chatView, f.approvals);
            var system = new TuiSystemCommands(f.api, f.state, f.chatView, f.approvals);
            var settings = new TuiSettingsCommands(f.api, f.state, f.chatView, f.approvals);
            var data = new TuiDataCommands(f.api, f.state, f.chatView, f.approvals);
            var program = new TuiProgramCommands(f.api, f.state);
            var groups = List.of(chat, research, account, system, settings, data, program);

            int total = 0;
            var union = new java.util.HashSet<String>();
            for (var g : groups) {
                total += g.commands().size();
                union.addAll(g.commands());
            }
            assertEquals(total, union.size(), "命令不得跨组重复: " + union);

            var router = f.router();
            assertEquals(ORDER, router.commands(), "补全清单必须保持原顺序");
            for (String cmd : ORDER) {
                if ("/quit".equals(cmd)) continue;
                assertTrue(union.contains(cmd), "ORDER 命令必须有归属组: " + cmd);
            }
            assertTrue(union.contains("/h"), "/h 是 help 的别名");
            assertFalse(ORDER.contains("/h"), "别名不占补全清单");

            // 注册到分组的命令（别名 /h、主循环的 /quit 除外）必须全部出现在补全清单。
            var expected = new java.util.TreeSet<>(union);
            expected.remove("/h");
            expected.remove("/quit");
            var listed = new java.util.TreeSet<>(router.commands());
            listed.remove("/quit");
            assertEquals(expected, listed,
                "router 补全清单必须覆盖所有分组命令（/h 别名除外）");
        }
    }

    @Test
    void missingGroupFailsFastAndUnknownCommandsDoNotHitBackend() throws Exception {
        try (var f = new Fixture()) {
            var chat = new TuiChatCommands(f.api, f.state, f.chatView, f.approvals);
            assertThrows(IllegalArgumentException.class,
                () -> new TuiCommandRouter(List.of(chat), ORDER),
                "ORDER 里的命令没有归属组时构造必须 fail-fast");

            var router = f.router();
            f.route(router, "/wat 1 2 3");
            assertTrue(f.output().contains("未知命令 /wat — /help 查看"), f.output());
            assertTrue(f.requests.isEmpty(), "未知命令不得触网: " + f.requests);

            f.route(router, "/quit");
            assertTrue(f.output().contains("未知命令 /quit"), "quit 由主循环处理，不进 router");
            assertTrue(router.commands().contains("/quit"), "补全仍需 /quit");
        }
    }

    @Test
    void splitFourTokensIsPreservedByTuiMainEntry() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("analysis", body -> new Fixture.Resp(200, "text/event-stream", ""));
            var tui = new TuiMain(f.baseUrl);
            var method = TuiMain.class.getDeclaredMethod("command", String.class,
                org.jline.terminal.Terminal.class);
            method.setAccessible(true);

            method.invoke(tui, "/diag 600519 value quick", f.term);

            var analysis = f.requests.stream().filter(r -> r.contains("/api/analysis/600519/stream"))
                .findFirst().orElseThrow();
            assertTrue(analysis.contains("mode=quick"), analysis);
            assertTrue(analysis.contains("account=default"), analysis);
            // 注：split("\\s+",4) 下第 5 段会并入 parts[3]（mode），account 参数不可达，
            // 见报告“观察”；这里用 4 段合法输入钉住参数位。
        }
    }

    @Test
    void chatTurnClosesWithDividerAfterAnswer() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("chat/stream", body -> new Fixture.Resp(200, "text/event-stream",
                "data: {\"event\":\"tool.start\",\"payload\":{\"name\":\"get_quote\",\"args\":\"300750\"}}\n"
                    + "data: {\"event\":\"tool.end\",\"payload\":{\"result\":\"ok\",\"elapsedMs\":\"1\"}}\n"
                    + "data: {\"event\":\"message.delta\",\"payload\":{\"index\":0,\"delta\":\"最终答案\\n\"}}\n"
                    + "data: {\"event\":\"run.result\",\"payload\":{\"data\":{\"type\":\"TEXT\",\"text\":\"最终答案\"}}}\n\n"));
            var chat = new TuiChatCommands(f.api, f.state, f.chatView, f.approvals);
            chat.chat("你好", f.term);
            f.term.writer().flush();
            String text = f.output();
            int answer = text.indexOf("最终答案");
            assertTrue(answer >= 0, text);
            assertTrue(text.lastIndexOf("──") > answer, "回答结束后要有收尾分割线: " + text);
            assertEquals(2, text.lines().filter(l -> l.contains("──")).count(),
                "用户输入后、整轮输出结束后各一条强线，中间不加线: " + text);
            assertTrue(text.indexOf("──") < answer, "用户输入与 agent 输出之间要有强分隔线: " + text);
            int summary = text.indexOf("本轮工具调用");
            assertTrue(summary > answer, text);
            int summaryStart = text.lastIndexOf('\n', summary) + 1;
            String summaryLine = text.substring(summaryStart, text.indexOf('\n', summary));
            assertTrue(summaryLine.startsWith("  ┄┄ 本轮工具调用 1 次 "),
                "工具摘要上方恢复弱分隔线: " + text);
            String[] afterSummary = text.substring(text.indexOf('\n', summary) + 1).split("\n", -1);
            assertEquals("  get_quote ×1", afterSummary[0], text);
            assertTrue(afterSummary[1].startsWith("  ──"),
                "工具摘要第二行与收尾 divider 不得留空行: " + text);
        }
    }

    @Test
    void diagnosisResultEntryLoadsSavedDetailReport() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("history", body -> new Fixture.Resp(200, "application/json",
                "{\"history\":[{\"code\":\"300750\",\"name\":\"宁德时代\",\"date\":\"2026-12-25\","
                    + "\"decision\":\"UNDERWEIGHT\",\"confidence\":62,\"position\":0,"
                    + "\"investStyle\":\"value\",\"orchestration\":\"dag\",\"degraded\":false,"
                    + "\"keyFactor\":\"安全边际不足\",\"reasoning\":\"【核心依据】纯文本也可以着色\","
                    + "\"invalidation\":\"跌破165元\",\"confidenceBasis\":\"仅一项硬数据\","
                    + "\"investmentPlan\":\"计划全文 here\","
                    + "\"tradingPlan\":\"分批限价\","
                    + "\"debateSummary\":\"=== 艾古理论观察员 独立审视 ===\\n质疑全文\","
                    + "\"riskDebateSummary\":\"风险辩论全文\","
                    + "\"assumptions\":\"[{\\\"assumption\\\":\\\"毛利率守住22%\\\",\\\"impactIfWrong\\\":\\\"critical\\\"}]\","
                    + "\"analystReports\":\"[{\\\"role\\\":\\\"analyst_technical\\\",\\\"summary\\\":\\\"技术摘要\\\",\\\"sentiment\\\":\\\"neutral\\\",\\\"confidence\\\":70}]\"}]}"));
            var chat = new TuiChatCommands(f.api, f.state, f.chatView, f.approvals);
            chat.chat("300750诊断结果", f.term);
            f.term.writer().flush();
            String text = f.output();
            assertTrue(text.contains("━━ 诊断结论"), text);
            assertTrue(text.contains("▌核心依据"), text);
            assertTrue(text.contains("▌投资计划") && text.contains("计划全文 here"), text);
            assertTrue(text.contains("▌多轮辩论") && text.contains("质疑全文"), text);
            assertTrue(text.contains("▌分析师报告") && text.contains("技术摘要"), text);
            assertEquals(2, text.lines().filter(l -> l.contains("──")).count(), text);
            assertTrue(text.indexOf("──") < text.indexOf("诊断结论"), "用户输入与详情之间要有强分隔线: " + text);

            var chatRequests = f.requests.stream().filter(r -> r.contains("/api/chat/stream")).count();
            assertEquals(0, chatRequests, "诊断结果入口必须在 TUI 本地读账本，不再发起一轮 chat");
        }
    }

    @Test
    void chatAndSessionCommandsDelegate() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("session/new", body -> new Fixture.Resp(200, "application/json",
                "{\"sessionId\":\"sess-1\"}"));
            f.routes.put("chat/stop", body -> new Fixture.Resp(200, "application/json",
                "{\"stopped\":true,\"status\":{\"pendingHitl\":0}}"));
            f.routes.put("chat/history", body -> new Fixture.Resp(200, "application/json",
                "{\"sessions\":[{\"sessionId\":\"sess-1\",\"preview\":\"你好\",\"messageCount\":2}],\"current\":\"sess-1\"}"));
            var router = f.router();

            f.route(router, "/new");
            assertEquals("sess-1", f.state.activeSessionId());
            assertTrue(f.requests.stream().anyMatch(r -> r.contains("/api/chat/session/new")
                && r.contains("userId=local")), f.requests.toString());

            f.route(router, "/stop");
            assertTrue(f.output().contains("已请求停止当前运行"), f.output());
            assertTrue(f.bodies.get(f.bodies.size() - 1).contains("\"sessionId\":\"sess-1\""),
                f.bodies.get(f.bodies.size() - 1));

            f.route(router, "/sessions");
            assertTrue(f.output().contains("你好"), f.output());
            assertTrue(f.output().contains("●"), f.output());

            f.route(router, "/switch");
            assertTrue(f.output().contains("/switch <序号|会话id前缀>"), f.output());
        }
    }

    @Test
    void researchCommandsValidateArgumentsAndEncodeQuery() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("diagnosis/search", body -> new Fixture.Resp(200, "application/json",
                "{\"results\":[]}"));
            f.routes.put("invalidations", body -> new Fixture.Resp(200, "application/json",
                "{\"tickets\":[],\"count\":0}"));
            var router = f.router();

            f.route(router, "/search");
            assertTrue(f.output().contains("/search <关键词>"), f.output());

            f.route(router, "/search 白酒龙头");
            assertTrue(f.requests.stream().anyMatch(r -> r.contains("/api/diagnosis/search")
                && r.contains("limit=8")), f.requests.toString());
            assertTrue(f.output().contains("无匹配诊断记录"), f.output());

            f.route(router, "/val");
            assertTrue(f.output().contains("/val <代码|名称|简称>"), f.output());

            f.route(router, "/bt a b");
            assertTrue(f.output().contains("/bt <策略> <起YYYY-MM-DD> <止YYYY-MM-DD>"), f.output());

            f.route(router, "/inv 600519");
            assertTrue(f.requests.stream().anyMatch(r -> r.contains("/api/invalidations?code=600519")),
                f.requests.toString());
            assertTrue(f.output().contains("暂无验证单"), f.output());
        }
    }

    @Test
    void accountAndApprovalCommandsRespectSessionState() throws Exception {
        try (var f = new Fixture()) {
            f.routes.put("accounts/missing", body -> new Fixture.Resp(404, "application/json",
                "{\"error\":\"no\"}"));
            f.routes.put("accounts", body -> new Fixture.Resp(200, "application/json",
                "{\"accounts\":[{\"id\":\"default\",\"name\":\"本地\",\"investStyle\":\"value\","
                    + "\"cash\":100,\"initialCash\":100}]}"));
            f.routes.put("settings/tui", body -> new Fixture.Resp(200, "application/json", "{}"));
            var router = f.router();

            f.route(router, "/accounts");
            assertTrue(f.output().contains("本地"), f.output());
            assertTrue(f.output().contains("* default") || f.output().contains("*  default")
                || f.output().contains("* default"), f.output());

            f.route(router, "/account missing");
            assertTrue(f.output().contains("账号不存在或不可用"), f.output());
            assertEquals("default", f.state.activeAccountId(), "失败不得切换账号");

            f.route(router, "/mode");
            assertTrue(f.output().contains("当前没有活动会话"), f.output());

            f.route(router, "/approvals");
            assertTrue(f.output().contains("当前没有活动会话"), f.output());
        }
    }

    @Test
    void helpIsDerivedFromRouterAndCoversEveryCommand() throws Exception {
        try (var f = new Fixture()) {
            var router = f.router();
            f.route(router, "/help");
            String help = f.output();
            for (String cmd : router.commands()) {
                if ("/quit".equals(cmd) || "/help".equals(cmd)) continue;   // 帮助不自列/quit 单独说明
                assertTrue(help.contains(cmd), "help 缺少命令: " + cmd + "\n" + help);
            }
            assertTrue(help.contains("/mode"), help);
            assertTrue(help.contains("/approvals"), help);
        }
    }

    @Test
    void systemSettingsAndDataValidation() throws Exception {
        try (var f = new Fixture()) {
            var router = f.router();

            f.route(router, "/trace");
            assertTrue(f.output().contains("工具轨迹"), f.output());

            f.route(router, "/theme");
            assertTrue(f.output().contains("主题"), f.output());

            f.route(router, "/key");
            assertTrue(f.output().contains("/key llm | /key search"), f.output());

            f.route(router, "/key nope");
            assertTrue(f.output().contains("未知目标 nope"), f.output());

            f.route(router, "/web");
            assertTrue(f.output().contains("/web on | /web off"), f.output());

            f.route(router, "/backfill abc");
            assertTrue(f.output().contains("用法: /backfill <6 位代码>"), f.output());

            f.route(router, "/backfill 600519 bad-date");
            assertTrue(f.output().contains("since 需为 YYYY-MM-DD"), f.output());

            f.routes.put("data/coverage", body -> new Fixture.Resp(200, "application/json",
                "{\"kline\":{\"earliest\":\"2020-01-01\",\"latest\":\"2026-01-01\",\"covered\":1,\"total\":2}}"));
            f.route(router, "/coverage");
            assertTrue(f.output().contains("全市场数据覆盖"), f.output());
            assertTrue(f.output().contains("2020-01-01"), f.output());
        }
    }

    @Test
    void tuiMainHasNoCommandMethodsAndCompleterUsesRouter() throws Exception {
        for (String method : List.of("accountsCommand", "approvalsCommand", "approvalModeCommand",
            "backfillCommand", "coverageCommand", "setup", "keyCommand", "webCommand",
            "traceCommand", "marginCommand", "northCommand", "help", "attachFile",
            "switchSession", "listSessions", "backtest", "resolveStock")) {
            assertFalse(java.util.Arrays.stream(TuiMain.class.getDeclaredMethods())
                    .anyMatch(m -> m.getName().equals(method)),
                "命令私有方法必须已移出 TuiMain: " + method);
        }
        var field = TuiMain.class.getDeclaredField("router");
        assertEquals(TuiCommandRouter.class, field.getType());

        try (var f = new Fixture()) {
            var tui = new TuiMain(f.baseUrl);
            var completerMethod = TuiMain.class.getDeclaredMethod("completer");
            completerMethod.setAccessible(true);
            var completer = (Completer) completerMethod.invoke(tui);

            var routerField = TuiMain.class.getDeclaredField("router");
            routerField.setAccessible(true);
            var router = (TuiCommandRouter) routerField.get(tui);
            assertEquals(router.commands().stream().filter(c -> c.startsWith("/mod")).toList(),
                complete(completer, "/mod"), "补全候选必须来自 router.commands");
            assertEquals(router.commands().stream().filter(c -> c.startsWith("/qui")).toList(),
                complete(completer, "/qui"));
            assertEquals(List.of(), complete(completer, "mod"), "非 / 开头不给候选");
            assertEquals(router.commands(), complete(completer, "/"), "补全清单 == router.commands");
        }
    }

    private static List<String> complete(Completer completer, String word) throws Exception {
        ParsedLine line = (ParsedLine) Proxy.newProxyInstance(
            ParsedLine.class.getClassLoader(), new Class<?>[]{ParsedLine.class},
            (proxy, method, args) -> {
                if (method.getName().equals("word")) return word;
                if (method.getName().equals("toString")) return word;
                if (method.getName().equals("hashCode")) return word.hashCode();
                if (method.getName().equals("equals")) return proxy == args[0];
                return defaultVal(method.getReturnType());
            });
        var candidates = new ArrayList<Candidate>();
        completer.complete(null, line, candidates);
        return candidates.stream().map(Candidate::value).toList();
    }

    private static Object defaultVal(Class<?> type) {
        if (!type.isPrimitive()) return null;
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        return 0;
    }
}
