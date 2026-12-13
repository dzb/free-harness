package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.ToolDef;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientSseClientTransport;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.client.transport.ServerParameters;
import io.modelcontextprotocol.client.transport.StdioClientTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单个 MCP server 的客户端包装 — 吸收自 solon-ai `McpClientProvider` 的三个关键决策：
 *
 * <ol>
 *   <li><b>schema 透传</b>：MCP 的 inputSchema 不解析进自有模型——从
 *       {@link McpSchema.JsonSchema} record 重构回 JSON 字符串，经
 *       {@link ToolDef#fromRawSchema} 进 LLM 工具面；执行器就是闭包
 *       {@code args -> callTool(name, args)}</li>
 *   <li><b>懒连接</b>：首次工具调用才 {@code initialize()}（没配 MCP server 就零开销）</li>
 *   <li><b>自愈</b>：传输错误自动 close → 重连 → 重放请求（有限次）</li>
 * </ol>
 *
 * <p>线程安全：{@code ReentrantLock} 守卫连接建立（freeway 事务按线程绑定同连接的
 * 惯例与 KLineStore.transactional 一致）。</p>
 */
public final class McpClientProvider {

    private static final Logger LOG = LoggerFactory.getLogger(McpClientProvider.class);
    private static final int MAX_RETRIES = 2;

    private final McpServerConfig config;
    private final ReentrantLock lock = new ReentrantLock();

    // 轮次 4 修复 #3：跨线程读写（工具调用虚拟线程 / reconnect）——volatile 可见性
    private volatile McpSyncClient client;
    private volatile boolean initialized;
    /** 连接失败后的冷却时间戳（指数退避：失败次数 × 2^attempt 秒，上限 60s）。 */
    private volatile long connectBackoffUntilMs;
    private int connectFailures;
    /** loopback 固定目标代理；远程 MCP transport 每次连接一个。 */
    private volatile PinnedProxy pinnedProxy;

    private final com.jujin.harness.infra.web.EgressPolicy egress;

    public McpClientProvider(McpServerConfig config) {
        this(config, com.jujin.harness.infra.web.EgressPolicy.publicPolicy());
    }

    public McpClientProvider(McpServerConfig config,
                             com.jujin.harness.infra.web.EgressPolicy egress) {
        this.config = config;
        this.egress = egress != null ? egress
            : com.jujin.harness.infra.web.EgressPolicy.publicPolicy();
    }

    /** 远程 MCP 出口策略（连接前调用；allowlist 拒绝抛 IllegalArgumentException）。 */
    public void checkRemoteEgress() {
        try {
            egress.check(config.url(),
                com.jujin.harness.infra.web.EgressPolicy.Purpose.MCP_REMOTE);
        } catch (com.jujin.harness.infra.web.EgressException e) {
            throw new IllegalArgumentException("MCP server url 被出口策略拒绝: "
                + e.getMessage(), e);
        }
    }

    public String name() { return config.name(); }
    public boolean enabled() { return config.enabled(); }

    // ── 连接生命周期 ────────────────────────────────────────

    private boolean ready() {
        if (!config.enabled()) return false;
        if (initialized) return true;
        long now = System.currentTimeMillis();
        if (now < connectBackoffUntilMs) return false;  // 冷却中
        lock.lock();
        try {
            if (initialized) return true;
            if (now < connectBackoffUntilMs) return false;
            connect();
            initialized = true;
            connectFailures = 0;
            LOG.info("MCP server [{}] connected ({})", config.name(), config.transport());
            return true;
        } catch (Exception e) {
            connectFailures++;
            long backoff = Math.min(1000L * (1L << Math.min(connectFailures, 6)), 60_000);
            connectBackoffUntilMs = System.currentTimeMillis() + backoff;
            closeProxy();
            LOG.warn("MCP server [{}] connect failed (attempt {}): {} — backoff {}ms",
                config.name(), connectFailures, e.getMessage(), backoff);
            return false;
        } finally {
            lock.unlock();
        }
    }

    private void connect() {
        // 远程 URL 只解析一次：SDK 的 HttpClient 走 loopback 固定目标代理，
        // 代理只连这个 IP，避免 SDK 内部再次 DNS 解析造成 rebinding TOCTOU。
        if (config.url() != null && !config.url().isBlank()
            && config.transport() != McpServerConfig.Transport.STDIO) {
            try {
                // allowlist 先判：不触达 DNS；public 模式再走 SSRF。
                checkRemoteEgress();
                var target = com.jujin.harness.infra.web.SsrfGuard.resolvePublic(config.url());
                pinnedProxy = PinnedProxy.start(target);
            } catch (com.jujin.harness.infra.web.SsrfGuard.SsrfException e) {
                throw new IllegalArgumentException("MCP server url SSRF 拦截: " + e.getMessage(), e);
            } catch (java.io.IOException e) {
                throw new IllegalArgumentException("MCP server 固定目标代理启动失败: " + e.getMessage(), e);
            }
        }
        if (config.transport() != McpServerConfig.Transport.STDIO && pinnedProxy == null) {
            throw new IllegalArgumentException("远程 MCP transport 需要固定目标代理（url 为空？）");
        }
        McpSyncClient c = switch (config.transport()) {
            case STDIO -> McpClient.sync(new StdioClientTransport(ServerParameters
                    .builder(config.command())
                    .args(config.args().toArray(new String[0]))
                    .env(addEnv(config.env()))
                    .build(), io.modelcontextprotocol.json.McpJsonMapper.getDefault()))
                .requestTimeout(java.time.Duration.ofSeconds(30))
                .clientInfo(new McpSchema.Implementation("free-harness", "0.1.7"))
                .build();
            case SSE -> McpClient.sync(HttpClientSseClientTransport.builder(config.url())
                    .customizeClient(b -> b.proxy(pinnedProxy.selector()))
                    .build())
                .requestTimeout(java.time.Duration.ofSeconds(30))
                .clientInfo(new McpSchema.Implementation("free-harness", "0.1.7"))
                .build();
            case STREAMABLE -> McpClient.sync(HttpClientStreamableHttpTransport
                    .builder(config.url())
                    .customizeClient(b -> b.proxy(pinnedProxy.selector()))
                    .build())
                .requestTimeout(java.time.Duration.ofSeconds(30))
                .clientInfo(new McpSchema.Implementation("free-harness", "0.1.7"))
                .build();
        };
        c.initialize();
        this.client = c;
    }

    private static Map<String, String> addEnv(Map<String, String> userEnv) {
        // SDK 需要 stdio 子进程继承最小环境；用户 env 追加其上
        var env = new LinkedHashMap<>(userEnv);
        String path = System.getenv("PATH");
        if (path != null) env.put("PATH", path);
        return env;
    }

    private void closeQuietly() {
        if (client != null) {
            try { client.close(); } catch (Exception ignored) {}
            client = null;
        }
        closeProxy();
        initialized = false;
    }

    private void closeProxy() {
        var p = pinnedProxy;
        pinnedProxy = null;
        if (p != null) p.close();
    }

    private void reconnect() {
        // 轮次 4 修复 #3：reconnect 此前无锁——两个并发工具调用同时撞传输错误会
        // 各自重连，被覆盖的 client 永不 close（stdio 子进程孤儿）。与 connect 同锁。
        lock.lock();
        try {
            closeQuietly();
            connect();
            initialized = true;
        } finally {
            lock.unlock();
        }
    }

    // ── 工具发现（schema 透传）──────────────────────────────

    /** 发现工具并转为 ToolDef（MCP inputSchema 透传，执行器 = callTool 闭包）。 */
    public List<ToolDef> tools() {
        if (!ready()) return List.of();
        try {
            return convert(client.listTools());
        } catch (RuntimeException e) {  // SDK 传输故障为非受检异常
            LOG.warn("MCP [{}] listTools transport error: {} — reconnecting", config.name(), e.getMessage());
            try {
                reconnect();
                return convert(client.listTools());
            } catch (Exception e2) {
                LOG.error("MCP [{}] listTools failed after reconnect: {}", config.name(), e2.getMessage());
                return List.of();
            }
        }
    }

    private List<ToolDef> convert(McpSchema.ListToolsResult result) {
        var out = new ArrayList<ToolDef>();
        if (result.tools() == null) return out;
        var used = new java.util.HashSet<String>();
        for (McpSchema.Tool t : result.tools()) {
            // solon-ai 决策：inputSchema 不二次建模 —— 从 JsonSchema record 重构 JSON 字符串透传
            String schema = jsonSchemaToString(t.inputSchema());
            String desc = (t.description() != null ? t.description() : "")
                + (t.title() != null && !t.title().isBlank() ? "（" + t.title() + "）" : "");
            // MCP 工具名不保证符合 LLM function 名规范（可能含大写/连字符/点），
            // 对外名做规范化；调用时仍用 server 原始工具名（不问自答地改写会打不中）
            String exposed = uniqueName(exposedName(config.name(), t.name()), used);
            String wireName = t.name();
            out.add(ToolDef.fromRawSchema(exposed, desc, schema, false,
                args -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    if (args != null) for (String k : args.keySet()) m.put(k, args.get(k));
                    return callTool(wireName, m);
                }));
        }
        return out;
    }

    /** {@code mcp_<server>_<tool>} 规范化为 {@code [a-z][a-z0-9_]{1,63}}。 */
    static String exposedName(String server, String tool) {
        // 轮次 7 治理：上游驼峰名先转 snake（getWeather → get_weather）——
        // 此前直接 toLowerCase 产生粘连（mcp_x_getweather），蛇形约定唯一未覆盖入口
        String camel = tool.replaceAll("([a-z0-9])([A-Z])", "$1_$2");
        String s = ("mcp_" + server + "_" + camel).toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[^a-z0-9_]+", "_")
            .replaceAll("_+", "_");
        if (s.length() > 64) s = s.substring(0, 64);
        if (!s.matches("[a-z][a-z0-9_]{1,63}"))
            throw new IllegalArgumentException("MCP 工具名规范化后仍非法: " + server + "/" + tool);
        return s;
    }

    private static String uniqueName(String base, java.util.Set<String> used) {
        if (used.add(base)) return base;
        for (int i = 2; ; i++) {
            String cand = base.length() <= 60 ? base + "_" + i : base.substring(0, 60) + "_" + i;
            if (used.add(cand)) return cand;
        }
    }

    /** JsonSchema record → JSON 字符串（type/properties/required 透传）。 */
    static String jsonSchemaToString(McpSchema.JsonSchema js) {
        if (js == null) return "{\"type\":\"object\"}";
        var m = new LinkedHashMap<String, Object>();
        m.put("type", js.type() != null ? js.type() : "object");
        if (js.properties() != null) m.put("properties", js.properties());
        if (js.required() != null && !js.required().isEmpty()) m.put("required", js.required());
        if (js.additionalProperties() != null) m.put("additionalProperties", js.additionalProperties());
        return JsonUtils.toJson(m);
    }

    // ── 工具调用（自动重连重放）──────────────────────────────

    /** 调用 MCP 工具，返回 TextContent 拼接文本（失败抛异常给上层分类）。 */
    public String callTool(String toolName, Map<String, Object> args) {
        if (!ready()) throw new IllegalStateException("MCP server [" + config.name() + "] not connected");
        try {
            return extractText(client.callTool(new McpSchema.CallToolRequest(toolName, args)));
        } catch (RuntimeException e) {  // SDK 传输故障为非受检异常
            LOG.warn("MCP [{}] callTool {} transport error: {} — reconnecting",
                config.name(), toolName, e.getMessage());
            reconnect();
            return extractText(client.callTool(new McpSchema.CallToolRequest(toolName, args)));
        }
    }

    private static String extractText(McpSchema.CallToolResult result) {
        if (result == null || result.content() == null) return "";
        var sb = new StringBuilder();
        for (var c : result.content()) {
            if (c instanceof McpSchema.TextContent tc) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(tc.text());
            } else {
                sb.append('\n').append('[').append(c.type()).append(" content]");
            }
        }
        String text = sb.toString();
        if (result.isError() != null && result.isError())
            throw new IllegalStateException("MCP tool error: " + text);
        return text;
    }


    /** 供诊断：连接状态。 */
    public boolean isConnected() { return initialized; }

    /** 关闭连接（stdio 会同时终止子进程）。 */
    public void close() {
        lock.lock();
        try {
            closeQuietly();
        } finally {
            lock.unlock();
        }
    }
}
