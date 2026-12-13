package com.jujin.harness.infra.mcp;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.agent.tool.ToolDef;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP 工具门面 — 加载 {@code ~/.free-harness/mcp.json}，聚合所有启用 server 的工具，
 * 对上层（诊断 agent）暴露与 {@code WebToolsService} 同形的两件套：
 * {@code tools()} + {@code execute(name, args)}。
 *
 * <p><b>启动不被 MCP 拖住</b>：工具发现必须连 server，而 server 可能是慢的/挂的。
 * 因此发现走后台虚拟线程（{@code warmAsync}），{@code tools()} 只等一个很短的预算
 * （{@link #WARM_WAIT_MS}，缺省 2s）就返回当前快照——宁可少几个工具，不让一次
 * 挂掉的 MCP server 把应用启动或首次诊断堵住。</p>
 *
 * <p><b>同名先注册者胜</b>（cindy 决策）：工具名已按 {@code mcp_<server>_<tool>}
 * 拼接，不同 server 仍可能撞名，先到者占位，后来者丢弃并告警——防止用户自建 server
 * 冒名顶替内置工具面。</p>
 *
 * <p>配置源优先级：{@code MCP_SERVERS}（内联 JSON）&gt; {@code MCP_CONFIG_FILE}
 * &gt; {@code ~/.free-harness/mcp.json}。文件不存在 = 零 server = 零开销。</p>
 */
public class McpToolsService {

    private static final Logger LOG = LoggerFactory.getLogger(McpToolsService.class);
    /** tools() 等待后台发现的预算；超时即返回当前快照。 */
    private static final long WARM_WAIT_MS = 2_000;

    private final boolean enabled;
    /** 显式配置路径；空 = 用默认路径（每次解析，测试可重定向 user.home）。 */
    private final String configFileOverride;
    /** 内联 JSON 配置（容器化部署用），非空则忽略文件。 */
    private final String inlineServers;
    /** 工具数安全天花板（防失控）；细粒度降级在 McpExternalAbility 四阶段。 */
    private final int maxTools;

    private final ReentrantLock lock = new ReentrantLock();
    private final AtomicBoolean warming = new AtomicBoolean();
    // 轮次 4 修复 #4：reload 复位 warming 后在飞 warm 与新 warm 竞争，败者已连
    // provider 静默弃置（stdio 子进程泄漏）——代际号使旧代结果失效并自清
    private final java.util.concurrent.atomic.AtomicLong warmGeneration = new java.util.concurrent.atomic.AtomicLong();
    private volatile List<McpClientProvider> providers = List.of();
    private volatile List<ToolDef> cachedTools = List.of();
    private volatile CountDownLatch warmLatch = new CountDownLatch(1);
    private volatile boolean loaded;

    private final com.jujin.harness.infra.web.EgressPolicy egress;

    /** 兼容旧测试/嵌入：默认 public 出口策略。 */
    public McpToolsService(boolean enabled, String configFileOverride,
                           String inlineServers, int maxTools) {
        this(enabled, configFileOverride, inlineServers, maxTools,
            com.jujin.harness.infra.web.EgressPolicy.publicPolicy());
    }

    @Inject
    public McpToolsService(
        @Symbol("${MCP_ENABLED:true}") boolean enabled,
        @Symbol("${MCP_CONFIG_FILE:}") String configFileOverride,
        @Symbol("${MCP_SERVERS:}") String inlineServers,
        @Symbol("${MCP_MAX_TOOLS:200}") int maxTools,
        com.jujin.harness.infra.web.EgressPolicy egress
    ) {
        this.enabled = enabled;
        this.configFileOverride = configFileOverride != null ? configFileOverride.strip() : "";
        this.inlineServers = inlineServers != null ? inlineServers.strip() : "";
        this.maxTools = maxTools > 0 ? maxTools : 200;
        this.egress = egress != null ? egress
            : com.jujin.harness.infra.web.EgressPolicy.publicPolicy();
    }

    public boolean enabled() { return enabled; }

    // ── 配置加载 ────────────────────────────────────────────

    Path configFile() {
        if (!configFileOverride.isEmpty()) return Path.of(configFileOverride);
        return com.jujin.harness.kernel.DataLayout.mcpJson();
    }

    /** 读配置并建立 provider（不连接）。文件缺失/损坏 = 空列表 + 告警，绝不抛。 */
    List<McpClientProvider> load() {
        String json = null;
        if (!inlineServers.isEmpty()) {
            json = inlineServers;
        } else {
            Path f = configFile();
            if (Files.isRegularFile(f)) {
                try {
                    json = Files.readString(f, StandardCharsets.UTF_8);
                } catch (Exception e) {
                    LOG.warn("MCP 配置读取失败 {}: {}", f, e.getMessage());
                    return List.of();
                }
            }
        }
        if (json == null || json.isBlank()) return List.of();
        try {
            return parse(json).stream()
                .map(c -> new McpClientProvider(c, egress))
                .toList();
        } catch (Exception e) {
            LOG.warn("MCP 配置解析失败（忽略全部 server）: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 解析三种配置形态：
     * <ol>
     *   <li>裸数组 {@code [{...},{...}]}</li>
     *   <li>{@code {"servers":[...]}}</li>
     *   <li>Claude Desktop 风格 {@code {"mcpServers":{"name":{...}}}}</li>
     * </ol>
     */
    static List<McpServerConfig> parse(String json) {
        Object root = JsonUtils.parse(json);
        var out = new ArrayList<McpServerConfig>();
        if (root instanceof JsonArray arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonObject o = arr.getObject(i);
                if (o != null) out.add(McpServerConfig.fromMap(o.toMap()));
            }
            return out;
        }
        if (root instanceof JsonObject obj) {
            Object servers = obj.get("servers");
            if (servers == null) servers = obj.get("mcp_servers");
            if (servers instanceof JsonArray arr) {
                for (int i = 0; i < arr.size(); i++) {
                    JsonObject o = arr.getObject(i);
                    if (o != null) out.add(McpServerConfig.fromMap(o.toMap()));
                }
                return out;
            }
            Object named = obj.get("mcpServers");
            if (named instanceof JsonObject map) {
                for (String name : map.keySet()) {
                    if (!(map.get(name) instanceof JsonObject def)) continue;
                    var m = new LinkedHashMap<String, Object>(def.toMap());
                    m.putIfAbsent("name", name);
                    out.add(McpServerConfig.fromMap(m));
                }
                return out;
            }
            // 单 server 裸对象
            if (obj.get("name") != null) out.add(McpServerConfig.fromMap(obj.toMap()));
            return out;
        }
        throw new IllegalArgumentException("MCP 配置根节点必须是对象或数组");
    }

    // ── 工具发现（后台预热）────────────────────────────────

    /** 已发现工具（只读快照；首次调用会触发后台预热并短暂等待）。 */
    public List<ToolDef> tools() {
        if (!enabled) return List.of();
        ensureLoaded();
        if (!loaded) {
            try {
                warmLatch.await(WARM_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return cachedTools;
    }

    private void ensureLoaded() {
        if (warming.get()) return;
        if (!warming.compareAndSet(false, true)) return;
        warmGeneration.incrementAndGet();   // 新一代 warm 开始
        warmLatch = new CountDownLatch(1);
        Thread.ofVirtual().name("mcp-warm").start(this::warm);
    }

    private void warm() {
        long gen = warmGeneration.get();
        try {
            var ps = load();
            providers = ps;
            var all = new ArrayList<ToolDef>();
            var seen = new java.util.HashSet<String>();
            for (McpClientProvider p : ps) {
                if (!p.enabled()) continue;
                List<ToolDef> ts;
                try {
                    ts = p.tools();   // 首次触发连接 + listTools
                } catch (Exception e) {
                    LOG.warn("MCP server [{}] 工具发现失败: {}", p.name(), e.getMessage());
                    continue;
                }
                int dup = 0;
                for (ToolDef t : ts) {
                    // 同名先注册者胜 — 防冒名顶替
                    if (seen.add(t.name())) all.add(t);
                    else dup++;
                }
                if (dup > 0) LOG.warn("MCP server [{}] 有 {} 个工具与已注册工具同名，已丢弃", p.name(), dup);
            }
            if (all.size() > maxTools) {
                LOG.warn("MCP 工具数 {} 超过安全天花板 {}，丢弃 {} 个",
                    all.size(), maxTools, all.size() - maxTools);
                all = new ArrayList<>(all.subList(0, maxTools));
            }
            if (gen != warmGeneration.get()) {
                // 旧代 warm——期间发生过 reload：自己的结果作废，已连实例自清
                LOG.info("MCP warm 代际过期（{} ≠ {}）— 丢弃本次结果并清理已连实例", gen, warmGeneration.get());
                closeProviders(ps);
                return;
            }
            cachedTools = List.copyOf(all);
            loaded = true;
            LOG.info("MCP 工具面就绪: {} 个 server / {} 个工具", ps.size(), all.size());
        } catch (Exception e) {
            LOG.warn("MCP 预热失败: {}", e.getMessage());
            loaded = true;   // 失败也要放行，别让 tools() 每次都等满预算
        } finally {
            warmLatch.countDown();
        }
    }

    /** 关闭给定 provider 列表（warm 代际过期自清用；closeProviders 关的是当前字段）。 */
    private void closeProviders(List<McpClientProvider> ps) {
        for (var p : ps) {
            try { p.close(); } catch (Exception ignored) { }
        }
    }

    // ── AI 自举配置（soloncode ManagerTalent 思路：运行时加 server + 持久化 + 热生效）──

    /**
     * 新增（或同名覆盖）一个 MCP server 并持久化到 mcp.json，随后热重载生效。
     *
     * @throws IllegalStateException MCP_SERVERS 内联配置模式下只读
     * @throws IllegalArgumentException 配置缺 name/未知传输类型
     */
    public McpServerConfig addServer(Map<String, Object> def) {
        McpServerConfig cfg = McpServerConfig.fromMap(def);   // 校验先行
        // 轮次 7 审计 #2：HTTP 端点禁止 stdio 型——body 直接成为子进程命令行
        // （{"command":"bash","args":["-c","..."]} = 持久化 RCE）。stdio 一律走
        // 手工编辑 mcp.json（本机文件语义）；远程 url 型在连接期过 SSRF 校验
        // （McpClientProvider.connect——持久化允许，连接拦截）。
        requireFileWritable();
        if (cfg.transport() == McpServerConfig.Transport.STDIO) {
            throw new IllegalArgumentException(
                "HTTP 端点不接受 stdio 型 MCP server（子进程命令行注入面）— 请手工编辑 " + configFile().getFileName());
        }
        lock.lock();
        try {
            var list = new ArrayList<>(readExistingServers());
            list.removeIf(x -> x.name().equals(cfg.name()));  // 同名覆盖
            list.add(cfg);
            writeServers(list);
        } finally {
            lock.unlock();
        }
        reload();
        LOG.info("MCP server [{}] 已写入 {} 并热重载", cfg.name(), configFile());
        return cfg;
    }

    /** 移除一个 server 并持久化 + 热重载。 @return 是否确实存在并被删除 */
    public boolean removeServer(String name) {
        requireFileWritable();
        lock.lock();
        try {
            var list = new ArrayList<>(readExistingServers());
            boolean removed = list.removeIf(x -> x.name().equals(name));
            if (!removed) return false;
            writeServers(list);
        } finally {
            lock.unlock();
        }
        reload();
        LOG.info("MCP server [{}] 已移除并热重载", name);
        return true;
    }

    private void requireFileWritable() {
        if (!inlineServers.isEmpty()) throw new IllegalStateException(
            "当前 MCP 配置来自 MCP_SERVERS 内联环境变量，只读 — 请改为 mcp.json 文件模式");
    }

    private List<McpServerConfig> readExistingServers() {
        Path f = configFile();
        if (!Files.isRegularFile(f)) return List.of();
        try {
            return parse(Files.readString(f, StandardCharsets.UTF_8));
        } catch (Exception e) {
            LOG.warn("读取 {} 失败（按空配置处理）: {}", f, e.getMessage());
            return List.of();
        }
    }

    private void writeServers(List<McpServerConfig> list) {
        Path f = configFile();
        try {
            Files.createDirectories(f.getParent());
            var arr = new java.util.ArrayList<Map<String, Object>>();
            for (McpServerConfig c : list) arr.add(c.toMap());
            com.jujin.harness.kernel.AtomicWrite.writePrivate(
                f, JsonUtils.toPrettyJson(arr) + "\n");
            try {
                Files.setPosixFilePermissions(f, java.util.Set.of(
                    java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                    java.nio.file.attribute.PosixFilePermission.OWNER_WRITE));
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 文件系统：保持默认权限
            } catch (java.io.IOException e) {
                throw new IllegalStateException("mcp.json 权限收紧失败（POSIX）: "
                    + e.getMessage(), e);
            }
        } catch (Exception e) {
            throw new IllegalStateException("写 mcp.json 失败: " + e.getMessage(), e);
        }
    }

    /** 重新读配置（改 mcp.json 后无需重启）。 */
    public void reload() {
        lock.lock();
        try {
            closeProviders();
            cachedTools = List.of();
            loaded = false;
            warming.set(false);
            ensureLoaded();
        } finally {
            lock.unlock();
        }
    }

    // ── 工具执行 ────────────────────────────────────────────

    /** 分发一次 MCP 工具调用；未知名/未连接返回可读错误文本（不抛给 LLM 循环）。 */
    public String execute(String toolName, JsonObject args) {
        if (!enabled) return "MCP 工具已禁用（MCP_ENABLED=false）";
        for (ToolDef t : tools()) {
            if (!t.name().equals(toolName)) continue;
            try {
                return t.execute(args);
            } catch (Exception e) {
                LOG.warn("MCP 工具 {} 执行失败: {}", toolName, e.getMessage());
                return "MCP 工具执行失败: " + e.getMessage();
            }
        }
        return "Unknown tool: " + toolName;
    }

    // ── 诊断 ────────────────────────────────────────────────

    /** 每个 server 的连接/工具数快照（供 /api/health 或设置页展示）。 */
    public List<ServerStatus> status() {
        if (!enabled) return List.of();
        List<ToolDef> all = tools();
        var out = new ArrayList<ServerStatus>();
        for (McpClientProvider p : providers) {
            long n = all.stream().filter(t -> t.name().startsWith("mcp_" + sanitize(p.name()) + "_")).count();
            out.add(new ServerStatus(p.name(), p.enabled(), p.isConnected(), (int) n));
        }
        return out;
    }

    private static String sanitize(String s) {
        return s.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9_]+", "_").replaceAll("_+", "_");
    }

    public record ServerStatus(String name, boolean enabled, boolean connected, int toolCount) {}

    /** 进程退出时关掉所有 MCP 子进程/连接。 */
    public void close() {
        closeProviders();
    }

    private void closeProviders() {
        for (McpClientProvider p : providers) {
            try { p.close(); } catch (Exception ignored) { }
        }
        providers = List.of();
    }

    /** 测试桩 — 注入固定工具面，绕过 server 连接。 */
    static final class Stub extends McpToolsService {
        private final List<ToolDef> fixed;
        Stub(List<ToolDef> fixed) {
            super(true, "", "", 200);
            this.fixed = fixed;
        }
        @Override public List<ToolDef> tools() { return fixed; }
    }
}
