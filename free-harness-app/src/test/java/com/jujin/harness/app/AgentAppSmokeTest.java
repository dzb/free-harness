package com.jujin.harness.app;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.db.DbModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F6（审计 2026-11-19）：完整 14 模块 composition 的启动/关闭 smoke 测试。
 *
 * <p>此前 CI 只有部分模块的容器测试与 hook ordering 测试——AgentApp 的启动偏移
 * （缺失 binding / 端口 / 数据目录错误）只能靠人工 smoke 发现。本测试在 CI 里
 * 拉起与 {@code AgentApp.main} 相同的 14 个模块组合（不含 BootModule）：
 * <ul>
 *   <li>沙箱数据目录（harness.data.dir / harness.app.dir → @TempDir）；</li>
 *   <li>禁网：firstboot.skip / warmup.skip / catchup.skip / universe.autoseed=false，
 *       并预置 stocks.jsonl 缓存（StockInfoIndex 读缓存不触网）；</li>
 *   <li>端口 0（随机）；断言端口 &gt; 0 且 /healthz 200；</li>
 *   <li>close() 走完整停机路径（scheduler/executor/缓存关闭 hook 全部触发）。</li>
 * </ul>
 * 不触网、不写真实数据目录——hermetic，进 CI gate。前置：`HARNESS_RUNTIME_DIR` /
 * `HITHINK_FINANCE_API_KEY` / `FREEWAY_DB_*` / `FREEWAY_HTTP_SERVER_PORT`
 * 环境变量必须未设置（env 优先于 sysprop，无法从测试内覆盖）。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class AgentAppSmokeTest {

    private static final java.util.List<String> MANAGED_PROPS = java.util.List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.http.server.port",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

    private final java.util.Map<String, String> savedProps = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, String> savedFrameworkProps =
        new java.util.LinkedHashMap<>();
    private boolean frameworkSnapshotTaken;

    private void snapshotFrameworkProps() {
        if (frameworkSnapshotTaken) return;
        frameworkSnapshotTaken = true;
        for (String name : System.getProperties().stringPropertyNames()) {
            if ((name.startsWith("freeway.") || name.startsWith("harness."))
                && !MANAGED_PROPS.contains(name)) {
                savedFrameworkProps.put(name, System.getProperty(name));
            }
        }
    }

    @AfterEach
    void clearProps() {
        try {
            // 两次 boot 都检查默认键没有泄漏到 JVM（放这里避免首个断言失败后跳过）。
            for (String key : java.util.List.of("freeway.db.url", "freeway.db.username",
                    "freeway.db.password", "freeway.http.server.port")) {
                assertEquals(savedProps.get(key), System.getProperty(key),
                    "AppConfigLoader/AgentApp 不得向 JVM 泄漏配置 sysprop: " + key);
            }
            // D4：除测试显式管理的键外，全部 freeway.* / harness.* 键值集合必须保持不变。
            var after = new java.util.LinkedHashMap<String, String>();
            for (String name : System.getProperties().stringPropertyNames()) {
                if ((name.startsWith("freeway.") || name.startsWith("harness."))
                    && !MANAGED_PROPS.contains(name)) {
                    after.put(name, System.getProperty(name));
                }
            }
            assertEquals(savedFrameworkProps, after,
                "AppConfigLoader/AgentApp 不得泄漏/篡改非受管 freeway.*/harness.* sysprop");
        } finally {
            for (var e : savedProps.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
            savedProps.clear();
        }
    }

    @Test
    void fullCompositionBootsServesAndCloses(@TempDir Path dir) throws Exception {
        AppRuntime app = startApp(dir);

        try {
            int port = app.get(HttpServer.class).port();
            assertTrue(port > 0, "HTTP 必须在随机端口监听（实际 " + port + "）");

            // /healthz 聚合健康检查——必须 200（含 market-store/server 检查）
            HttpClient client = HttpClient.newHttpClient();
            HttpResponse<String> health = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/healthz")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), "healthz: " + health.body());

            // 路由身份清单可服务（freeway 2.0.0 元数据面 + 装配完整性旁证）
            HttpResponse<String> routes = client.send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/routes")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, routes.statusCode());
            assertTrue(routes.body().contains("/api/chat"), "chat 路由应注册");
            assertTrue(routes.body().contains("/api/backtest/run"), "回测路由应注册");

            // /api/tools 治理元数据（D2a）：旧字段仍在，新字段追加
            HttpResponse<String> tools = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/tools")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, tools.statusCode(), tools.body());
            assertTrue(tools.body().contains("\"readOnly\""), tools.body());
            assertTrue(tools.body().contains("\"resourceClass\""), tools.body());
            assertTrue(tools.body().contains("\"sideEffect\""), tools.body());
            assertTrue(tools.body().contains("\"maxConcurrent\""), tools.body());
            assertTrue(tools.body().contains("\"maxOutputChars\""), tools.body());

            // 工具审计查询 API（D2c-2）：只读、严格鉴权、不暴露路径/原文
            HttpResponse<String> audit = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/audit/tools?limit=10")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(200, audit.statusCode(), audit.body());
            assertTrue(audit.body().contains("\"count\""), audit.body());
            assertTrue(audit.body().contains("\"items\""), audit.body());
            HttpResponse<String> badLimit = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/audit/tools?limit=abc")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badLimit.statusCode(), badLimit.body());

            // 未命中的 /api/** 必须回 JSON 404，不能落到 SPA fallback 的 200 + index.html
            // （2026-11-21 实机：诊断历史接口少注册，前端拿到 HTML 后静默显示空数据）
            HttpResponse<String> unknown = client.send(
                HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + port + "/api/definitely-not-a-route")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
            assertEquals(404, unknown.statusCode(), "未注册的 /api 路径必须 404: " + unknown.body());
            assertTrue(unknown.body().contains("未知接口"),
                "必须是 JSON 错误体而不是 index.html: " + unknown.body());
            assertFalse(unknown.body().contains("<!doctype html"),
                "绝不能回 SPA 的 HTML: " + unknown.body());

            // CSRF：百分号编码路径不得绕过（/%61pi/... 会被路由解码成 /api/...）
            HttpResponse<String> encoded = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/%61pi/setup/test"))
                .header("Origin", "https://evil.example")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, encoded.statusCode(), "编码路径必须被 CSRF 拦截: " + encoded.body());

            // POST chat stream 路由必须存在：空 message 在 LLM 未配置时 503、已配置时 400，
            // 但绝不能是 404（否则 Web 唯一对话通道装配失败而前端 mock 测试仍全绿）。
            HttpResponse<String> postStream = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/stream"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"userId\":\"local\",\"message\":\"\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(postStream.statusCode() == 400 || postStream.statusCode() == 503,
                "POST /api/chat/stream 必须已注册: " + postStream.statusCode() + " " + postStream.body());
            assertNotEquals(404, postStream.statusCode(), postStream.body());

            // CSRF：有副作用的 GET（chat stream）带跨站 Referer 必须拒绝
            HttpResponse<String> crossGet = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/stream?message=x"))
                .header("Referer", "https://evil.example/")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, crossGet.statusCode(), "跨站 GET 必须被拦截: " + crossGet.body());

            // CSRF：无 Referer 的跨站 img（Sec-Fetch-Site: cross-site）也必须拒绝
            HttpResponse<String> crossFetch = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/stream?message=x"))
                .header("Sec-Fetch-Site", "cross-site")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, crossFetch.statusCode(), "Sec-Fetch-Site 跨站必须被拦截");

            // 同源浏览器 GET 正常；curl/TUI 无头 GET 也保持放行
            HttpResponse<String> sameOrigin = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/routes"))
                .header("Referer", "http://127.0.0.1:" + port + "/")
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, sameOrigin.statusCode(), "同源 GET 不应被拦截");

            // HITL 审批必须绑定 sessionId，不能靠“知道 toolCallId”跨会话批准
            HttpResponse<String> hitlNoSession = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/hitl/respond"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"toolCallId\":\"call-x\",\"decision\":\"allow\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, hitlNoSession.statusCode(),
                "缺少 sessionId 的 HITL 审批必须 400: " + hitlNoSession.body());
            // P0 会话受理：status/stop 端点必须可用；空闲会话 stop 返回 stopped=false
            HttpResponse<String> status = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/chat/status?sessionId=sess_none&userId=local&accountId=default"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, status.statusCode(), "chat status 应可读: " + status.body());
            assertTrue(status.body().contains("\"busy\":false"), status.body());

            HttpResponse<String> stop = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/stop"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"sess_none\",\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, stop.statusCode(), "chat stop 应可用: " + stop.body());
            assertTrue(stop.body().contains("\"stopped\":false"), stop.body());

            assertTrue(status.body().contains("\"queuedSteers\":0"), status.body());
            HttpResponse<String> steer = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/steer"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"sess_none\",\"message\":\"重点看风险\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, steer.statusCode(), "没有活跃运行时插话应 409: " + steer.body());
            assertTrue(steer.body().contains("\"reason\":\"no_active_run\""), steer.body());

            HttpResponse<String> queue = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/queue"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"sess_none\",\"message\":\"等我回来\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(409, queue.statusCode(), "没有活跃运行时排队应 409: " + queue.body());
            assertTrue(queue.body().contains("\"reason\":\"no_active_run\""), queue.body());

            HttpResponse<String> queueStatus = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/chat/queue?sessionId=sess_none&userId=local&accountId=default"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, queueStatus.statusCode(), queueStatus.body());
            assertTrue(queueStatus.body().contains("\"queued\":false"), queueStatus.body());

            // 会话目标：建 → 查 → 暂停 → 清（不经过 LLM；验证会话归属 + 状态机 + 路由）
            HttpResponse<String> newSession = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/chat/session/new?userId=local&accountId=default"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, newSession.statusCode(), newSession.body());
            String goalSession = com.jujin.freeway.commons.json.JsonUtils
                .parseObject(newSession.body()).getString("sessionId");
            assertNotNull(goalSession);

            // 深度诊断结果补写：无诊断账本记录时安全返回 recorded=false（路由/归属链路可用）
            HttpResponse<String> diagnosisRecord = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/diagnosis"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"" + goalSession + "\",\"code\":\"600519\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, diagnosisRecord.statusCode(), diagnosisRecord.body());
            assertTrue(diagnosisRecord.body().contains("\"recorded\":false"), diagnosisRecord.body());

            HttpResponse<String> regenerate = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/regenerate"
                        + "?sessionId=" + goalSession + "&userId=local&accountId=default"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, regenerate.statusCode(),
                "LLM 已就绪但无 user 时重新生成必须 404: " + regenerate.body());

            HttpResponse<String> goalCreate = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/goals"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"" + goalSession + "\","
                        + "\"objective\":\"完成估值研究\","
                        + "\"successCriteria\":\"给出三档估值\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, goalCreate.statusCode(), goalCreate.body());
            assertTrue(goalCreate.body().contains("完成估值研究"), goalCreate.body());

            HttpResponse<String> goalPause = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/goals/update"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"" + goalSession + "\",\"status\":\"paused\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, goalPause.statusCode(), goalPause.body());
            assertTrue(goalPause.body().contains("\"status\":\"paused\""), goalPause.body());

            HttpResponse<String> goalClear = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/goals?sessionId="
                        + goalSession + "&userId=local&accountId=default"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, goalClear.statusCode(), goalClear.body());
            assertTrue(goalClear.body().contains("\"cleared\":true"), goalClear.body());

            // 程序通知收件箱（C7a）：空箱列表/已读/清除 + 归属校验（不依赖 LLM）
            HttpResponse<String> inboxGet = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/program/notices?sessionId=" + goalSession
                        + "&userId=local&accountId=default"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, inboxGet.statusCode(), inboxGet.body());
            assertTrue(inboxGet.body().contains("\"unread\":0"), inboxGet.body());
            assertTrue(inboxGet.body().contains("\"notices\":[]"), inboxGet.body());

            HttpResponse<String> inboxRead = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/program/notices/read"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"sessionId\":\"" + goalSession + "\","
                        + "\"userId\":\"local\",\"accountId\":\"default\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, inboxRead.statusCode(), inboxRead.body());
            assertTrue(inboxRead.body().contains("\"updated\":0"), inboxRead.body());

            HttpResponse<String> inboxDelete = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/program/notices?sessionId=" + goalSession
                        + "&userId=local&accountId=default"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, inboxDelete.statusCode(), inboxDelete.body());
            assertTrue(inboxDelete.body().contains("\"cleared\":0"), inboxDelete.body());

            HttpResponse<String> inboxBadId = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/program/notices?sessionId=../escape"
                        + "&userId=local&accountId=default"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, inboxBadId.statusCode(), "非法 sessionId 必须 400: " + inboxBadId.body());

            HttpResponse<String> inboxForbidden = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/program/notices?sessionId=sess_unknown&userId=local&accountId=default"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, inboxForbidden.statusCode(),
                "未知/不归属会话必须 404: " + inboxForbidden.body());

            // 文档 RAG：文本入库 → 片段检索 → 列表 → 删除
            HttpResponse<String> docIngest = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/documents"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                    "{\"userId\":\"local\",\"title\":\"减持新规笔记\","
                        + "\"content\":\"减持新规自 2026 年起实施。\\n\\n过渡期安排另行通知。\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(201, docIngest.statusCode(), docIngest.body());
            String docId = com.jujin.freeway.commons.json.JsonUtils
                .parseObject(docIngest.body()).getString("docId");
            assertNotNull(docId);

            HttpResponse<String> docSearch = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/documents/search?q=减持新规&userId=local&limit=5"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, docSearch.statusCode(), docSearch.body());
            assertTrue(docSearch.body().contains("减持新规"), docSearch.body());

            HttpResponse<String> docList = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/documents?userId=local"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, docList.statusCode(), docList.body());
            assertTrue(docList.body().contains(docId), docList.body());

            HttpResponse<String> docDelete = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/documents?docId="
                        + docId + "&userId=local"))
                .DELETE().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, docDelete.statusCode(), docDelete.body());
            assertTrue(docDelete.body().contains("\"deleted\":true"), docDelete.body());

            // 数据导出：对话/诊断/组合为附件下载（loopback 通过 AdminAuth）
            HttpResponse<String> msgSearch = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/chat/search?q=茅台&userId=local&accountId=default&limit=10"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, msgSearch.statusCode(), msgSearch.body());
            assertTrue(msgSearch.body().contains("\"count\""), msgSearch.body());

            HttpResponse<String> chatExport = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/export/chat?sessionId="
                        + goalSession + "&userId=local&accountId=default&format=json"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, chatExport.statusCode(), chatExport.body());
            assertTrue(chatExport.headers().firstValue("Content-Disposition").orElse("")
                .contains("attachment"), chatExport.headers().map().toString());

            HttpResponse<String> diagExport = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/export/diagnosis?code=600519&format=csv"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, diagExport.statusCode(), diagExport.body());

            HttpResponse<String> pfExport = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/export/portfolio?account=default&format=csv"))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, pfExport.statusCode(), pfExport.body());
            assertTrue(pfExport.body().contains("type,id,date,code"), pfExport.body());
            truncatePersistenceContract(client, port, app, dir);
        } finally {
            app.close();   // 完整停机路径：scheduler exec / FlowDriver executor / 缓存 hook
        }
    }

    // D3：截断/regenerate 契约与完整 composition 共用同一次启动（不再同 JVM 二次 boot）。
    private void truncatePersistenceContract(HttpClient client, int port, AppRuntime app,
                                             Path dir) throws Exception {
        {
            HttpResponse<String> newSession = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port
                        + "/api/chat/session/new?userId=local&accountId=default"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, newSession.statusCode(), newSession.body());
            String goalSession = com.jujin.freeway.commons.json.JsonUtils
                .parseObject(newSession.body()).getString("sessionId");
            assertNotNull(goalSession);

            // 未知会话必须 404（不能把无归属 session 当成可截断）。
            HttpResponse<String> truncateUnknown = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/truncate"
                        + "?sessionId=sess_missing_persisted&userId=local&accountId=default"
                        + "&content=not-found"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, truncateUnknown.statusCode(), truncateUnknown.body());

            // 编辑重发：先放一条可匹配的 user 消息，200 响应必须暴露 persisted:true。
            var sessions = app.get(com.jujin.harness.app.chat.ChatSessionStore.class);
            sessions.addMessageWithResult(goalSession,
                com.jujin.harness.app.chat.ChatMessage.user("edit-me"));
            // 已有消息但 content 不匹配：仍必须 404（不能假成功）。
            HttpResponse<String> truncateNoMatch = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/truncate"
                        + "?sessionId=" + goalSession + "&userId=local&accountId=default"
                        + "&content=not-found"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, truncateNoMatch.statusCode(), truncateNoMatch.body());

            HttpResponse<String> truncateOk = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/truncate"
                        + "?sessionId=" + goalSession + "&userId=local&accountId=default"
                        + "&content=edit-me"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, truncateOk.statusCode(), truncateOk.body());
            assertTrue(truncateOk.body().contains("\"persisted\":true"), truncateOk.body());
            assertTrue(truncateOk.body().contains("\"truncatedFrom\":\"content\""),
                truncateOk.body());
            assertTrue(sessions.getMessages(goalSession).isEmpty(),
                "200 响应必须真的截掉匹配消息，不能只改标志位");

            // regenerate 成功态：persisted 字段必须暴露。
            sessions.addMessageWithResult(goalSession,
                com.jujin.harness.app.chat.ChatMessage.user("regen-me"));
            HttpResponse<String> regenerateOk = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/regenerate"
                        + "?sessionId=" + goalSession + "&userId=local&accountId=default"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, regenerateOk.statusCode(), regenerateOk.body());
            assertTrue(regenerateOk.body().contains("\"persisted\":true"), regenerateOk.body());
            assertTrue(regenerateOk.body().contains("\"message\":\"regen-me\""),
                regenerateOk.body());
            assertTrue(regenerateOk.body().contains("\"regenerated\":true"), regenerateOk.body());
            assertTrue(sessions.getMessages(goalSession).isEmpty(),
                "regenerate 200 必须真的截掉最后一条 user");

            // persisted=false 的 HTTP 面：用同名 .tmp 目录让原子写确定性失败。
            sessions.addMessageWithResult(goalSession,
                com.jujin.harness.app.chat.ChatMessage.user("fail-me"));
            Path sessionsDir = com.jujin.harness.kernel.DataLayout.sessionsDir();
            Path blocker = sessionsDir.resolve(goalSession + ".json.tmp");
            Files.createDirectories(blocker);
            try {
                HttpResponse<String> truncateFail = client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + "/api/chat/session/truncate"
                            + "?sessionId=" + goalSession + "&userId=local&accountId=default"
                            + "&content=fail-me"))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, truncateFail.statusCode(), truncateFail.body());
                assertTrue(truncateFail.body().contains("\"persisted\":false"),
                    truncateFail.body());
                assertTrue(Files.readString(sessionsDir.resolve(goalSession + ".json"))
                    .contains("fail-me"), "persisted=false 时磁盘仍是旧快照");
            } finally {
                Files.deleteIfExists(blocker);
            }

            // 旧 index 路径：仍兼容并返回 truncatedFrom=index。
            sessions.addMessageWithResult(goalSession,
                com.jujin.harness.app.chat.ChatMessage.user("index-me"));
            HttpResponse<String> truncateIndex = client.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/chat/session/truncate"
                        + "?sessionId=" + goalSession + "&userId=local&accountId=default&index=0"))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, truncateIndex.statusCode(), truncateIndex.body());
            assertTrue(truncateIndex.body().contains("\"truncatedFrom\":\"index\""),
                truncateIndex.body());
            assertTrue(truncateIndex.body().contains("\"persisted\":true"),
                truncateIndex.body());

        }
    }

    private AppRuntime startApp(Path dir) throws Exception {
        snapshotFrameworkProps();
        for (String key : MANAGED_PROPS) {
            if (!savedProps.containsKey(key)) savedProps.put(key, System.getProperty(key));
        }
        String envRuntime = System.getenv("HARNESS_RUNTIME_DIR");
        if (envRuntime != null && !envRuntime.isBlank()) {
            fail("HARNESS_RUNTIME_DIR 环境变量优先于 sysprop，无法保证 smoke 沙箱；"
                + "请用 `env -u HARNESS_RUNTIME_DIR jeno test` 运行");
        }
        String envHithink = System.getenv("HITHINK_FINANCE_API_KEY");
        if (envHithink != null && !envHithink.isBlank()) {
            fail("HITHINK_FINANCE_API_KEY 会让启动期日历同步触网；"
                + "请用 `env -u HITHINK_FINANCE_API_KEY jeno test` 运行");
        }
        for (String key : java.util.List.of("FREEWAY_DB_URL", "FREEWAY_DB_USERNAME",
                "FREEWAY_DB_PASSWORD", "FREEWAY_HTTP_SERVER_PORT")) {
            String env = System.getenv(key);
            if (env != null && !env.isBlank()) {
                fail(key + " 环境变量会击穿 smoke 沙箱；请用 `env -u " + key + " jeno test` 运行");
            }
        }
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        // freeway.db.* 不设 sysprop——由 AppConfigLoader 的 AppDefaultsProvider tier
        // 兜底（F2 端到端验证：完整 composition 下默认值 provider 生效且零 sysprop 泄漏）。
        // 禁网开关（值等于生产语义：跳过自举采集，不改变装配）
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        // 墙钟 tick（2026-11-23）：启动即补跑当天任务——CI 里必须关掉，
        // 否则会在 smoke 容器里真跑全市场采集/自动诊断
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        // 让 regenerate 的成功路径可达；测试不会真正发起 LLM 请求。
        System.setProperty("LLM_API_KEY", "sk-test");

        // 镜像 AgentApp.initDataDirs 的最小前置：app 级数据目录先建出来
        // （DataLayout.applyDataDir 把 harness.app.dir 原样作为 appDataDir）
        Files.createDirectories(dir.resolve("app"));
        Files.createDirectories(dir.resolve("data"));

        // 预置股票索引缓存 → 直接使用读取侧 DataLayout.cacheDir()，避免路径漂移触网
        Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
        assertEquals(dir.resolve("app").resolve("cache"), cacheDir,
            "cacheDir 必须使用 app 级覆盖并落在 @TempDir 沙箱");
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("stocks.jsonl"),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");

        // 与 AgentApp.main 相同的模块组合（含 .config + autoDiscovery(false)）
        return FreewayApp.create(
            new AppModule(),
            new com.jujin.harness.app.chat.ChatModule(),
            new com.jujin.harness.app.profile.ProfileModule(),
            new com.jujin.harness.app.web.EventStreamModule(),
            new DbModule(), new com.jujin.harness.market.DataModule(),
            new com.jujin.harness.infra.InfraModule(),
            new com.jujin.harness.app.diagnosis.DiagnosisModule(), new com.jujin.harness.app.backtest.BacktestModule(),
            new com.jujin.harness.app.portfolio.PortfolioModule(),
            new com.jujin.harness.app.ops.OpsModule(), new com.jujin.harness.app.scheduler.SchedulerModule(),
            new FlowModule(), new HttpModule())
            .config(AppConfigLoader.load(AgentApp.class.getClassLoader()))
            .autoDiscovery(false)
            .start();
    }
}
