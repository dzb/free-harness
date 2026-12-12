package com.jujin.harness.agent.tool;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一工具抽象 — 吸收自 solon-ai `FunctionTool` 三来源合一的设计。
 *
 * <p>手写 schema 工具、（未来的）注解工具、（未来的）MCP 工具全部归一到此形状：
 * name + description + inputSchema(JSON Schema 字符串) + 执行闭包。MCP 接入时的
 * 关键决策（solon-ai `FunctionToolDesc` 已验证）：**MCP 的 JSON Schema 不二次建模，
 * 字符串透传**，执行器就是一个闭包。</p>
 *
 * <p>不可变；经 {@link #builder(String)} 构建。</p>
 */
/*
 * 动词前缀词表（轮次 7 治理成文）——新工具命名对表：
 *   get_      单对象读（按 id/code 取一个）        get_quote / get_valuation_history
 *   list_     集合读                              list_watchlist / list_invalidations
 *   search_   模糊/全文检索                       search_news / lookup_stock / search_documents
 *   ask_      对话式问询某角色                    ask_analyst
 *   deepen_/ensure_/resolve_  数据面专属（补数/就绪/归一）  refresh_data / ensure_data / data_status
 *   add_/remove_/record_/settle_/submit_  写操作（审批语义按写分级）  watchlist_add / record_trade / settle_invalidation
 *   memory_/web_/mcp_  域前缀优先于动词           memory_search / web_fetch / mcp_call_tool
 * 命名由 {@link #validateName} 强制蛇形（小写字母开头，[a-z0-9_]）。
 */

public final class ToolDef {

    /** 资源类别（治理元数据；不改变权限/审批行为）。 */
    public enum ResourceClass { LIGHT, NETWORK, HEAVY, FINANCIAL }

    /** 副作用类别：READ 只读、WRITE 写、TRADE 真实资金交易。 */
    public enum SideEffect { READ, WRITE, TRADE }

    private final String name;
    private final String description;
    /** JSON Schema（object 形态）的字符串表示 — 直接序列化进 LLM function 定义。 */
    private final String inputSchema;
    private final boolean readOnly;
    /**
     * 硬审批闸：即使会话处于 AUTO 模式、即使本会话已记住同类批准，也必须逐次询问。
     * 用于不可恢复（删除）、重资源（全量回填/网格标定）与真实资金操作。
     */
    private final boolean alwaysAsk;
    /** 执行预算（毫秒）；0 = 不限（由底层客户端自身超时兜底）。 */
    private final long timeoutMs;
    /** 治理元数据：资源类别/副作用/并发上限/输出上限（0 = 未声明/不限）。 */
    private final ResourceClass resourceClass;
    private final SideEffect sideEffect;
    private final int maxConcurrent;
    private final int maxOutputChars;

    private final Executor executor;

    /** 工具执行器：入参为 LLM tool_call 的 arguments JSON 对象，返回文本（进 LLM 上下文）。 */
    @FunctionalInterface
    public interface Executor {
        /** 返回 String（旧工具）或 {@link ToolReply}（带状态的新工具）。 */
        Object execute(JsonObject args) throws Exception;
    }

    private ToolDef(Builder b) {
        this.name = b.name;
        this.description = b.description;
        this.inputSchema = b.schema.toString();
        this.readOnly = b.readOnly;
        this.alwaysAsk = b.alwaysAsk;
        this.timeoutMs = b.timeoutMs;
        ResourceClass rc = b.resourceClass != null ? b.resourceClass : ResourceClass.LIGHT;
        SideEffect se = b.sideEffect != null ? b.sideEffect
            : (b.readOnly ? SideEffect.READ : SideEffect.WRITE);
        validateGovernance(name, b.readOnly, b.alwaysAsk, rc, se,
            b.maxConcurrent, b.maxOutputChars);
        this.resourceClass = rc;
        this.sideEffect = se;
        // HEAVY 未显式声明并发上限 → 默认 1（串行）；其余 0 = 不限。
        this.maxConcurrent = b.maxConcurrent > 0 ? b.maxConcurrent
            : (rc == ResourceClass.HEAVY ? 1 : 0);
        this.maxOutputChars = b.maxOutputChars;
        this.executor = b.executor;
    }

    private static void validateGovernance(String name, boolean readOnly, boolean alwaysAsk,
                                          ResourceClass resourceClass, SideEffect sideEffect,
                                          int maxConcurrent, int maxOutputChars) {
        if (readOnly && sideEffect != SideEffect.READ) {
            throw new IllegalArgumentException("工具 " + name + " 只读但 sideEffect=" + sideEffect);
        }
        if (!readOnly && sideEffect == SideEffect.READ) {
            throw new IllegalArgumentException("工具 " + name + " 非只读但 sideEffect=READ");
        }
        if (sideEffect == SideEffect.TRADE && !alwaysAsk) {
            throw new IllegalArgumentException("工具 " + name + " TRADE 必须 alwaysAsk");
        }
        if (maxConcurrent < 0) {
            throw new IllegalArgumentException("工具 " + name + " maxConcurrent 不能为负");
        }
        if (maxOutputChars < 0) {
            throw new IllegalArgumentException("工具 " + name + " maxOutputChars 不能为负");
        }
    }

    /** fromRawSchema / degraded 专用（绕过 Builder 的 schema 累积）。 */
    private ToolDef(String name, String description, String rawSchema, boolean readOnly,
                    boolean alwaysAsk, long timeoutMs, ResourceClass resourceClass,
                    SideEffect sideEffect, int maxConcurrent, int maxOutputChars,
                    Executor executor) {
        this.name = name;
        this.description = description;
        this.inputSchema = rawSchema;
        this.readOnly = readOnly;
        this.alwaysAsk = alwaysAsk;
        this.timeoutMs = timeoutMs;
        validateGovernance(name, readOnly, alwaysAsk, resourceClass, sideEffect,
            maxConcurrent, maxOutputChars);
        this.resourceClass = resourceClass;
        this.sideEffect = sideEffect;
        this.maxConcurrent = maxConcurrent;
        this.maxOutputChars = maxOutputChars;
        this.executor = executor;
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    private static void validateName(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9_]{1,63}"))
            throw new IllegalArgumentException(
                "工具名必须小写字母开头、含小写字母/数字/下划线、2-64 字符: " + name);
    }

    /** 手拼 JSON Schema 片段的字符串转义（反斜杠最先，防二次转义）。 */
    private static String escapeJson(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"")
            .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
    }

    /**
     * MCP 工具桥接（吸收自 solon-ai `FunctionToolDesc` 的透传决策）：
     * MCP server 返回的 inputSchema **不解析进自有模型**，JSON 字符串原样透传；
     * 执行器就是闭包 {@code args -> callTool(name, args)}。
     *
     * @param rawSchema JSON Schema 的 JSON 字符串（object 形态）
     */
    public static ToolDef fromRawSchema(String name, String description,
                                        String rawSchema, boolean readOnly, Executor executor) {
        validateName(name);
        if (rawSchema == null || rawSchema.isBlank())
            rawSchema = "{\"type\":\"object\"}";
        // 校验是合法 JSON 对象（防坏 schema 直接进 LLM 工具面）
        JsonObject parsed = JsonUtils.parseObject(rawSchema);
        if (parsed == null) throw new IllegalArgumentException("rawSchema 不是合法 JSON 对象");
        return new ToolDef(name, description != null ? description.strip() : "",
            rawSchema, readOnly, false, 0,
            readOnly ? ResourceClass.LIGHT : ResourceClass.HEAVY,
            readOnly ? SideEffect.READ : SideEffect.WRITE,
            readOnly ? 0 : 1, 0, executor);
    }

    public String name() { return name; }
    public String description() { return description; }
    /** JSON Schema 字符串（可直接嵌入 LLM function 定义的 parameters 字段）。 */
    public String inputSchema() { return inputSchema; }
    /** JSON Schema 的 Map 形态（LLM 请求体里 parameters 要的是对象，不是字符串）。 */
    public Map<String, Object> inputSchemaMap() {
        JsonObject o = JsonUtils.parseObject(inputSchema);
        return o != null ? o.toMap() : Map.of("type", "object");
    }
    /** 只读工具 = 无副作用（供权限层自动放行的静态证据）。 */
    public boolean readOnly() { return readOnly; }

    /** 治理元数据：资源类别（LIGHT/NETWORK/HEAVY/FINANCIAL）。 */
    public ResourceClass resourceClass() { return resourceClass; }

    /** 治理元数据：副作用（READ/WRITE/TRADE）。 */
    public SideEffect sideEffect() { return sideEffect; }

    /** 治理元数据：并发上限；0 = 未声明（限流接线在后续切片）。 */
    public int maxConcurrent() { return maxConcurrent; }

    /** 治理元数据：输出上限字符；0 = 未声明。 */
    public int maxOutputChars() { return maxOutputChars; }

    /** 硬审批闸：AUTO 模式与「总是允许」记忆都不能绕过。 */
    public boolean alwaysAsk() { return alwaysAsk; }

    /** 执行预算（毫秒）；0 = 不限。 */
    public long timeoutMs() { return timeoutMs; }

    /** 带状态执行：String → legacy 包装；ToolReply 原样；其他 → JSON/toString。 */
    public ToolReply executeReply(JsonObject args) throws Exception {
        Object r = executor.execute(args != null ? args : JsonUtils.parseObject("{}"));
        if (r instanceof ToolReply reply) return reply;
        if (r == null) return ToolReply.legacy("");
        if (r instanceof String s) return ToolReply.legacy(s);
        return ToolReply.legacy(com.jujin.freeway.commons.json.JsonUtils.toJson(r));
    }

    public String execute(JsonObject args) throws Exception {
        return executeReply(args).text();
    }

    /**
     * 降级视图（MCP 网关四阶段用）— 保留原执行器与只读标记，替换描述与 schema。
     * 阶段 2 把完整 schema 换成空对象桩以省 token，细节经 {@code mcp_tool_detail} 取回。
     */
    public ToolDef degraded(String newDescription, String stubSchema) {
        return new ToolDef(name, newDescription, stubSchema, readOnly, alwaysAsk, timeoutMs,
            resourceClass, sideEffect, maxConcurrent, maxOutputChars, executor);
    }

    // ── Builder ─────────────────────────────────────────────

    public static final class Builder {
        private final String name;
        private String description = "";
        private final StringBuilder schema = new StringBuilder();
        private boolean schemaClosed;
        private boolean readOnly;
        private boolean alwaysAsk;
        private long timeoutMs;
        private ResourceClass resourceClass;
        private SideEffect sideEffect;
        private int maxConcurrent;
        private int maxOutputChars;
        private Executor executor;
        /** 属性名 → (type, required, description) 的有序累积，用于惰性拼 JSON Schema。 */
        private final Map<String, Prop> props = new LinkedHashMap<>();

        private record Prop(String type, boolean required, String description) {}

        private Builder(String name) {
            validateName(name);
            this.name = name;
        }

        public Builder description(String d) { this.description = d != null ? d.strip() : ""; return this; }

        /** 声明一个 string 属性。 */
        public Builder param(String pname, String description) {
            return param(pname, "string", true, description);
        }

        public Builder param(String pname, String description, boolean required) {
            return param(pname, "string", required, description);
        }

        private static final java.util.Set<String> VALID_TYPES =
            java.util.Set.of("string", "number", "integer", "boolean", "array", "object");

        /** 声明任意类型属性（number/integer/boolean/array/string/object）。 */
        public Builder param(String pname, String type, boolean required, String description) {
            if (schemaClosed) throw new IllegalStateException("build() 已调用，不能再加参数");
            String t = type != null ? type : "string";
            // 类型写错会让 OpenAI 兼容网关直接 400（实测 MiMo "Invalid request parameters"）
            if (!VALID_TYPES.contains(t))
                throw new IllegalArgumentException(
                    "参数 " + pname + " 的类型非法: " + t + "（合法: " + VALID_TYPES + "）");
            props.put(pname, new Prop(t, required,
                description != null ? description : ""));
            return this;
        }

        /** 标记只读（无副作用）— 权限层自动放行的静态证据。 */
        public Builder readOnly() { this.readOnly = true; return this; }

        /**
         * 标记硬审批闸：会话 AUTO 模式与「总是允许」记忆都不放过，每次都要人工确认。
         * 只用于不可恢复 / 重资源 / 资金类操作，不要当普通写工具标签。
         */
        public Builder alwaysAsk() { this.alwaysAsk = true; return this; }

        /** 执行预算（毫秒）— 超时返回错误文本，防慢源拖住整轮工具循环。 */
        public Builder timeoutMs(long ms) { this.timeoutMs = Math.max(0, ms); return this; }

        public Builder executor(Executor e) { this.executor = e; return this; }

        // ── 治理元数据（不改变 readOnly/alwaysAsk/timeoutMs 语义） ──
        public Builder resource(ResourceClass rc) { this.resourceClass = rc; return this; }
        public Builder sideEffect(SideEffect se) { this.sideEffect = se; return this; }
        public Builder heavy() { this.resourceClass = ResourceClass.HEAVY; return this; }
        public Builder network() { this.resourceClass = ResourceClass.NETWORK; return this; }
        public Builder financial() { this.resourceClass = ResourceClass.FINANCIAL; return this; }
        /** 真实资金操作：TRADE + 硬审批闸（构建期仍会校验 alwaysAsk）。 */
        public Builder trade() {
            this.sideEffect = SideEffect.TRADE;
            this.alwaysAsk = true;
            return this;
        }
        public Builder maxConcurrent(int n) { this.maxConcurrent = n; return this; }
        public Builder maxOutputChars(int n) { this.maxOutputChars = n; return this; }

        /** 从既有 LLM 工具定义形状迁移（手写 Map schema 的桥接）。 */
        public Builder fromLegacy(String description, Map<String, Object> parameters, Executor e) {
            this.description = description != null ? description : "";
            this.executor = e;
            if (parameters != null) {
                Object propsObj = parameters.get("properties");
                Object reqObj = parameters.get("required");
                java.util.Set<String> required = new java.util.HashSet<>();
                if (reqObj instanceof java.util.List<?> list)
                    for (Object o : list) required.add(String.valueOf(o));
                if (propsObj instanceof Map<?, ?> pm) {
                    for (var en : pm.entrySet()) {
                        String pname = String.valueOf(en.getKey());
                        String type = "string";
                        String desc = "";
                        if (en.getValue() instanceof Map<?, ?> pdef) {
                            Object t = pdef.get("type");
                            if (t != null) type = String.valueOf(t);
                            Object d = pdef.get("description");
                            if (d != null) desc = String.valueOf(d);
                        }
                        props.put(pname, new Prop(type, required.contains(pname), desc));
                    }
                }
            }
            return this;
        }

        public ToolDef build() {
            if (executor == null) throw new IllegalStateException("工具 " + name + " 缺少执行器");
            if (!schemaClosed) {
                // additionalProperties:false（solon-ai OpenAI strict 思路）— 压 LLM 幻觉参数
                schema.append("{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{");
                boolean first = true;
                for (var en : props.entrySet()) {
                    if (!first) schema.append(',');
                    first = false;
                    schema.append('"').append(escapeJson(en.getKey())).append("\":{\"type\":\"")
                          .append(en.getValue().type()).append('"');
                    if (!en.getValue().description().isEmpty())
                        schema.append(",\"description\":\"")
                              .append(escapeJson(en.getValue().description()))
                              .append('"');
                    schema.append('}');
                }
                schema.append("}");
                var req = props.entrySet().stream().filter(e -> e.getValue().required())
                    .map(java.util.Map.Entry::getKey).toList();
                if (!req.isEmpty()) {
                    schema.append(",\"required\":[");
                    for (int i = 0; i < req.size(); i++) {
                        if (i > 0) schema.append(',');
                        schema.append('"').append(req.get(i)).append('"');
                    }
                    schema.append(']');
                }
                schema.append("}");
                schemaClosed = true;
            }
            return new ToolDef(this);
        }
    }
}
