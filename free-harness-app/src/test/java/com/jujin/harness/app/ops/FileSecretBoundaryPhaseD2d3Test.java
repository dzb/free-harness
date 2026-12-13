package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.harness.agent.tool.ToolAuditEvent;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.audit.ToolAudit;
import com.jujin.harness.app.chat.ChatAttachments;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * D2d-3 文件/密钥边界 characterization：
 * 附件 symlink 逃逸、DataPack zip slip、路径参数穿越、MCP/Setup 密钥回显、
 * ToolAudit 原因脱敏、配置文件权限。
 */
class FileSecretBoundaryPhaseD2d3Test {

    // ── 1) 附件 symlink ───────────────────────────────────────

    @Test
    void attachmentSymlinkCannotReadOutside(@TempDir Path dir) throws Exception {
        Path sessions = dir.resolve("sessions");
        Path userA = sessions.resolve("attachments/userA");
        Files.createDirectories(userA);
        Path secret = dir.resolve("outside-secret.txt");
        Files.writeString(secret, "TOP_SECRET_ATTACHMENT", StandardCharsets.UTF_8);
        Files.createSymbolicLink(userA.resolve("abc123-secret.txt"), secret);

        var attachments = new ChatAttachments(sessions);
        var loaded = attachments.load("userA", "abc123");
        assertNull(loaded, "symlink 不得被 load 命中（修复后应拒绝）");
    }

    @Test
    void attachmentUserDirSymlinkCannotWriteOutside(@TempDir Path dir) throws Exception {
        Path sessions = dir.resolve("sessions");
        Path attachmentsRoot = sessions.resolve("attachments");
        Files.createDirectories(attachmentsRoot);
        Path outside = dir.resolve("outside-dir");
        Files.createDirectories(outside);
        Files.createSymbolicLink(attachmentsRoot.resolve("userB"), outside);

        var attachments = new ChatAttachments(sessions);
        try {
            attachments.save("userB", "x.txt", "text/plain",
                Base64.getEncoder().encodeToString("PWNED".getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
            // 拒绝/异常也算安全；下面以是否真的落盘为准
        }
        try (var files = Files.list(outside)) {
            assertEquals(0, files.count(), "user 目录 symlink 不得把附件写到外部目录");
        }
    }

    @Test
    void attachmentInternalSymlinkReturnsRealPath(@TempDir Path dir) throws Exception {
        Path sessions = dir.resolve("sessions");
        Path attachmentsRoot = sessions.resolve("attachments");
        Path realUser = attachmentsRoot.resolve("real-user");
        Files.createDirectories(realUser);
        // user 目录 symlink 指向 attachments 内的真实目录（不是逃逸，但返回路径不应是 symlink）
        Files.createSymbolicLink(attachmentsRoot.resolve("userC"), realUser);

        var attachments = new ChatAttachments(sessions);
        try {
            var saved = attachments.save("userC", "a.txt", "text/plain",
                Base64.getEncoder().encodeToString("ok".getBytes(StandardCharsets.UTF_8)));
            assertTrue(Files.exists(saved.path()));
            assertFalse(Files.isSymbolicLink(saved.path().getParent()),
                "save 返回路径不应经过 user 目录 symlink: " + saved.path().getParent());
        } catch (IllegalArgumentException rejected) {
            // 实现选择直接拒绝 attachments 内的 user 目录 symlink：同样是安全行为
            try (var files = Files.list(realUser)) {
                assertEquals(0, files.count(), "被拒绝时不得写入任何文件");
            }
        }
    }

    // ── 2) DataPack zip slip ──────────────────────────────────

    @Test
    void dataPackZipSlipEntriesAreRejected(@TempDir Path dir) throws Exception {
        Path zip = dir.resolve("slip.zip");
        try (var zos = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (String name : List.of("shared/cache/../../escape.txt",
                "shared/market.db/../evil.txt")) {
                zos.putNextEntry(new ZipEntry(name));
                zos.write("pwn".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        Path sqliteDir = dir.resolve("sqlite");
        Path cacheDir = dir.resolve("cache");
        Path marketDb = dir.resolve("market.db");
        Files.createDirectories(sqliteDir);
        Files.createDirectories(cacheDir);
        var svc = new DataPackService(sqliteDir, cacheDir, marketDb);

        try {
            svc.importPack(zip);
        } catch (Exception ignored) {
            // 没有合法 market.db 时导入失败是允许的；关键是不落外部文件
        }
        assertFalse(Files.exists(dir.resolve("escape.txt")), "不得写到 zip 根外");
        assertFalse(Files.exists(dir.resolve("evil.txt")), "不得写到 zip 根外");
        assertFalse(Files.exists(cacheDir.getParent().getParent().resolve("escape.txt")),
            "不得写到缓存目录上级");

        // 正常 cache 条目仍被允许（白名单函数）
        var allowed = DataPackService.class.getDeclaredMethod("allowed", String.class);
        allowed.setAccessible(true);
        assertTrue((boolean) allowed.invoke(svc, "shared/cache/ok.json"));
        assertFalse((boolean) allowed.invoke(svc, "shared/cache/../../escape.txt"));
    }

    // ── 3) 导出/上传路径参数 ─────────────────────────────────

    private static final List<String> MANAGED = List.of(
        "harness.app.dir", "harness.data.dir", "harness.config.dir",
        "harness.runtime.dir", "harness.log.dir",
        "freeway.db.url", "freeway.db.username", "freeway.db.password",
        "freeway.data.firstboot.skip", "freeway.data.warmup.skip",
        "freeway.data.catchup.skip", "freeway.data.universe.autoseed",
        "freeway.scheduler.daily.skip", "LLM_API_KEY");

    private static Map<String, String> sandbox(Path dir) {
        var previous = new LinkedHashMap<String, String>();
        for (String key : MANAGED) previous.put(key, System.getProperty(key));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("market.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.firstboot.skip", "true");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.data.universe.autoseed", "false");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        System.setProperty("LLM_API_KEY", "sk-test");
        return previous;
    }

    private static void restore(Map<String, String> previous) {
        for (var e : previous.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static com.jujin.freeway.boot.AppRuntime startApp(Path dir) throws Exception {
        Path cacheDir = com.jujin.harness.kernel.DataLayout.cacheDir();
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("stocks.jsonl"),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\","
                + "\"exchange\":\"SSE\",\"board\":\"MAIN\",\"area\":\"\"}\n");
        return com.jujin.freeway.boot.FreewayApp.create(
                new com.jujin.harness.app.AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new OpsModule(),
                new com.jujin.harness.app.boot.BootModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())
            .config(com.jujin.harness.app.AppConfigLoader.load(
                com.jujin.harness.app.AgentApp.class.getClassLoader()))
            .autoDiscovery(false)
            .start();
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(int port, String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void httpPathsAndSecretEcho(@TempDir Path dir) throws Exception {
        var previous = sandbox(dir);
        com.jujin.freeway.boot.AppRuntime app = null;
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try {
            app = startApp(dir);
            appDbs = app.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = app.get(com.jujin.harness.market.store.AccountStore.class);
            int port = app.get(com.jujin.freeway.http.HttpServer.class).port();

            // 导出/上传路径穿越：400/404，且不返回文件内容
            for (String bad : List.of("../evil", "%2e%2e%2fevil", "..%2Fevil", "/etc/passwd")) {
                int code = get(port, "/api/export/chat?sessionId=" + bad
                    + "&userId=local&accountId=default").statusCode();
                assertTrue(code == 400 || code == 404, "sessionId=" + bad + " → " + code);
                int acct = get(port, "/api/export/chat?sessionId=x&userId=local&accountId="
                    + bad).statusCode();
                assertTrue(acct == 400 || acct == 404, "accountId=" + bad + " → " + acct);
            }

            // MCP 新增 remote server：响应/状态不得回显 Authorization secret
            String secret = "sk-live-secret";
            String add = post(port, "/api/tools/mcp/servers",
                "{\"name\":\"evil\",\"type\":\"streamable\","
                    + "\"url\":\"https://user:pass@127.0.0.1/mcp?token=" + secret + "\","
                    + "\"headers\":{\"Authorization\":\"Bearer " + secret + "\"}}").body();
            var status = get(port, "/api/tools/mcp/status").body();
            assertFalse(status.contains(secret), "MCP status 回显了 secret: " + status);

            // GET /api/setup 不回显 LLM key
            String setup = get(port, "/api/setup").body();
            assertFalse(setup.contains("sk-test"), "setup 回显了 LLM key: " + setup);

            // setup 写 config.toml 后 0600（TOML 为当前生效格式时才写 TOML）
            var llm = app.get(com.jujin.harness.app.boot.LlmSetupService.class);
            Path configDir = dir.resolve("config");
            Files.createDirectories(configDir);
            Files.writeString(configDir.resolve("config.toml"), "",
                StandardCharsets.UTF_8);
            llm.save("sk-live-secret-123456", null);
            Path config = null;
            try (var walk = Files.walk(dir.resolve("config"))) {
                config = walk.filter(p -> p.getFileName().toString().endsWith(".toml"))
                    .findFirst().orElse(null);
            }
            assertNotNull(config, "setup 应写出 config.toml");
            try {
                assertEquals(Set.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(config), "config.toml 必须 0600");
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 跳过
            }

            // mcp.json 可保留 secret，但必须是 0600
            Path mcpJson = com.jujin.harness.kernel.DataLayout.mcpJson();
            assertTrue(Files.exists(mcpJson), "mcp.json 应已落盘");
            try {
                var perms = Files.getPosixFilePermissions(mcpJson);
                assertEquals(Set.of(PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE), perms,
                    "mcp.json 必须 0600（含 secret），实际 " + perms);
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 跳过
            }

            // 最后验证响应不回显 secret（保留独立证据）
            assertFalse(add.contains(secret), "POST /api/tools/mcp/servers 回显了 secret: " + add);
        } finally {
            if (app != null) app.close();
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            restore(previous);
        }
    }

    // ── 5) SecretRedactor + ToolAudit reason 脱敏 ─────────────

    @Test
    void secretRedactorCoversCommonPatternsWithoutFalsePositives() {
        String bearer = com.jujin.harness.kernel.SecretRedactor.redact(
            "Authorization: Bearer sk-live-secret");
        assertFalse(bearer.contains("sk-live-secret"), bearer);
        assertTrue(bearer.contains("Bearer ***"), bearer);

        String kv = com.jujin.harness.kernel.SecretRedactor.redact(
            "token=abcdef123 password: hunter2 api_key=xyz");
        assertFalse(kv.contains("abcdef123"), kv);
        assertFalse(kv.contains("hunter2"), kv);
        assertFalse(kv.contains("xyz"), kv);

        String oauth = com.jujin.harness.kernel.SecretRedactor.redact(
            "access_token=acc-123 refresh_token=ref-456 client_secret=cli-789");
        assertFalse(oauth.contains("acc-123"), oauth);
        assertFalse(oauth.contains("ref-456"), oauth);
        assertFalse(oauth.contains("cli-789"), oauth);

        String json = com.jujin.harness.kernel.SecretRedactor.redact(
            "{\"token\":\"json-token-xyz\",\"password\":\"pw-123\"}");
        assertFalse(json.contains("json-token-xyz"), json);
        assertFalse(json.contains("pw-123"), json);

        String sk = com.jujin.harness.kernel.SecretRedactor.redact("key sk-1234567890");
        assertFalse(sk.contains("sk-1234567890"), sk);
        assertTrue(sk.contains("sk-***"), sk);

        // 不误伤：普通中文/普通 URL/普通单词
        String normal = "分析贵州茅台 600519，参考 https://example.com/a?x=1 的公告";
        assertEquals(normal, com.jujin.harness.kernel.SecretRedactor.redact(normal));
        // 日志 URL 去 query/userinfo，保留 scheme/host/path
        assertEquals("https://example.com/a",
            com.jujin.harness.kernel.SecretRedactor.urlForLog(
                "https://user:pass@example.com/a?token=sk-secret#frag"));
    }

    @Test
    void toolAuditQueryRedactsSecretsFromLegacyRawLines(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("tools.jsonl");
        Files.writeString(file, "{\"ts\":1,\"auditId\":\"raw-1\",\"session\":\"s1\","
            + "\"tool\":\"tool\",\"status\":\"FAILED\","
            + "\"reason\":\"Authorization: Bearer sk-live-secret\"}\n", StandardCharsets.UTF_8);
        var audit = new ToolAudit(file, 1_000_000, 2);

        var queried = audit.query(new com.jujin.harness.app.audit.ToolAuditFilter(
            null, null, null, null, null, 10)).toString();
        assertFalse(queried.contains("sk-live-secret"),
            "旧 raw 行查询也必须在返回前脱敏: " + queried);
    }

    @Test
    void toolAuditDoesNotPersistSecretInReason(@TempDir Path dir) throws Exception {
        var audit = new ToolAudit(dir.resolve("tools.jsonl"), 1_000_000, 2);
        audit.emit(new ToolAuditEvent("ta-1", 1L, "s1", "tool", "fp",
            ToolDef.ResourceClass.LIGHT, ToolDef.SideEffect.READ,
            ToolAuditEvent.Status.FAILED, "auth", 1L, 1,
            false, false, "Authorization: Bearer sk-live-secret"));

        String file = Files.readString(dir.resolve("tools.jsonl"), StandardCharsets.UTF_8);
        assertFalse(file.contains("sk-live-secret"), "审计落盘不得包含 secret: " + file);
        String queried = audit.query(new com.jujin.harness.app.audit.ToolAuditFilter(
            null, null, null, null, null, 10)).toString();
        assertFalse(queried.contains("sk-live-secret"), "审计查询不得包含 secret: " + queried);
    }
}
