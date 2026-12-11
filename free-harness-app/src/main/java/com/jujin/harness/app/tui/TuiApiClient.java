package com.jujin.harness.app.tui;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * TUI 后端 HTTP 客户端（B5a 从 TuiMain 外移）。
 *
 * <p>URL 拼接/鉴权/超时与超时语义保持原样：baseUrl 去尾斜杠；{@code HARNESS_ADMIN_TOKEN}
 * 先读系统属性再读环境变量，非空时统一加 {@code Authorization: Bearer}（loopback 加了也无妨）。
 */
public final class TuiApiClient {

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();
    private final String baseUrl;
    /** 远程 TUI 的 admin token（HARNESS_ADMIN_TOKEN）；loopback 不需要。 */
    private final String adminToken;

    public TuiApiClient(String baseUrl) {
        this.baseUrl = baseUrl.endsWith("/")
            ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        String token = System.getProperty("HARNESS_ADMIN_TOKEN");
        if (token == null || token.isBlank()) token = System.getenv("HARNESS_ADMIN_TOKEN");
        this.adminToken = token == null || token.isBlank() ? null : token.strip();
    }

    public String baseUrl() {
        return baseUrl;
    }

    /** 非 loopback 直连时带 admin token；loopback 加了也无妨。 */
    private HttpRequest.Builder auth(HttpRequest.Builder builder) {
        return adminToken == null ? builder
            : builder.header("Authorization", "Bearer " + adminToken);
    }

    public String getRaw(String path) throws Exception {
        return getRaw(path, 60);
    }

    /** 带超时的 GET（秒）——首屏装饰性请求不该把进 prompt 拖住。 */
    public String getRaw(String path, int timeoutSeconds) throws Exception {
        var resp = http.send(auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
                .timeout(Duration.ofSeconds(timeoutSeconds)).GET().build(),
            HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200)
            throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    /** POST 但保留原始响应（补数端点会把 400 的地板拒绝文案回给用户，不能吞成异常）。 */
    /** DELETE（无 body）；返回响应体文本。 */
    public String deleteRaw(String path, int timeoutSeconds) throws Exception {
        var resp = http.send(auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(java.time.Duration.ofSeconds(timeoutSeconds))
            .DELETE().build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) {
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return resp.body();
    }

    public HttpResponse<String> postJsonRaw(String path) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        return http.send(req, HttpResponse.BodyHandlers.ofString());
    }

    public Map<String, Object> postJson(String path, Object body) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(Duration.ofMinutes(10))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(
                com.jujin.freeway.commons.json.JsonUtils.toJson(body))).build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400)
            throw new IllegalStateException("HTTP " + resp.statusCode() + ": " + resp.body());
        try {
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(resp.body());
            return obj != null ? obj.toMap() : new java.util.LinkedHashMap<>();
        } catch (Exception ignored) {
            // 与原 TuiMain.Json.parse 一致：200 但响应不是合法 JSON 时返回空对象，
            // 让调用方按“字段缺失”降级，而不是把整条命令炸掉。
            return new java.util.LinkedHashMap<>();
        }
    }

    public boolean healthCheck() {
        try {
            return http.send(auth(HttpRequest.newBuilder(URI.create(baseUrl + "/healthz")))
                .timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /** GET 流（SSE/进度）：返回未读取的 InputStream 响应，调用方负责关闭。 */
    public HttpResponse<java.io.InputStream> openStream(String url, Duration timeout) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(url)))
            .timeout(timeout).GET().build();
        return http.send(req, HttpResponse.BodyHandlers.ofInputStream());
    }

    /** POST JSON 并直接读流（HITL 续跑 SSE）。 */
    public HttpResponse<java.io.InputStream> postStream(String path, Object body,
                                                        Duration timeout) throws Exception {
        var req = auth(HttpRequest.newBuilder(URI.create(baseUrl + path)))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(
                com.jujin.freeway.commons.json.JsonUtils.toJson(body))).build();
        return http.send(req, HttpResponse.BodyHandlers.ofInputStream());
    }
}
