package com.jujin.harness.diagnosis;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import java.io.IOException;
import java.net.http.HttpClient;
import java.io.BufferedReader;
import java.nio.charset.StandardCharsets;
import java.io.InputStreamReader;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认 LLM 客户端 — 通过 HTTP 调用 DeepSeek/OpenAI 兼容 API。
 *
 * <p>单例无状态, 字段全为不可变配置。
 *
 * @see LlmClient
 */
public class HttpLlmClient implements LlmClient {

    private static final Logger LOG = LoggerFactory.getLogger(HttpLlmClient.class);

    /** Cumulative token counters across all instances (process lifetime). */
    private static final java.util.concurrent.atomic.AtomicLong TOKENS_PROMPT =
        new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong TOKENS_COMPLETION =
        new java.util.concurrent.atomic.AtomicLong();
    /** 其中由上游 prompt-cache 命中的部分 — 前缀稳定性纪律的度量（AGENTS.md 缓存禁令清单）。 */
    private static final java.util.concurrent.atomic.AtomicLong TOKENS_CACHE =
        new java.util.concurrent.atomic.AtomicLong();

    /** per-run（按 diagId）token 归集: [prompt, completion, calls] — MDC 经 FlowDriver 传播后可靠（审计 5.2/F-28）。 */
    private static final java.util.concurrent.ConcurrentHashMap<String, long[]> RUN_TOKENS =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** per-run token 预算上限（0 = 不限）。agent 自由模式必设——自由循环的 token 消耗方差是固定 DAG 的 3-20 倍。 */
    private static volatile long tokenBudget = 0;

    /** 设置 token 预算（进程级，所有 run 共享；0 = 不限）。 */
    public static void setTokenBudget(long maxTokens) { tokenBudget = maxTokens; }

    /** 取走并移除本次 run 的 token 账（无数据返回 null）。 */
    public static long[] drainRunTokens(String diagId) {
        return diagId == null ? null : RUN_TOKENS.remove(diagId);
    }

    static void creditRunTokens(long prompt, long completion) {
        var diagId = com.jujin.harness.market.DiagnosticContext.getDiagnosisId();
        if (diagId == null) return;
        long[] result = RUN_TOKENS.compute(diagId, (k, v) -> {
            var a = v == null ? new long[3] : v;
            a[0] += prompt;
            a[1] += completion;
            a[2]++;
            return a;
        });
        long budget = tokenBudget;
        if (budget > 0 && result != null) {
            long total = result[0] + result[1];
            if (total > budget) {
                throw new TokenBudgetExceededException(
                    "token 预算超限: " + total + " > " + budget + "（run " + diagId + "）");
            }
        }
    }

    /** token 预算超限 — 终止当前诊断 run（上层按"失败即弃不落缓存"处理）。 */
    public static class TokenBudgetExceededException extends RuntimeException {
        public TokenBudgetExceededException(String message) { super(message); }
    }

    /** Cumulative prompt tokens consumed since process start. */
    public static long totalPromptTokens() { return TOKENS_PROMPT.get(); }
    /** Cumulative completion tokens consumed since process start. */
    public static long totalCompletionTokens() { return TOKENS_COMPLETION.get(); }
    /** Cumulative prompt-cache hit tokens since process start（上游不报时为 0）。 */
    public static long totalCacheHitTokens() { return TOKENS_CACHE.get(); }
    /**
     * 进程级 prompt-cache 命中率（0-100 整数；无数据 -1）。
     * 基准：直连官方 ≥0.8（cindy §3.1 经验）——显著回落即前缀被改动破坏。
     */
    public static int cacheHitPercent() {
        long p = TOKENS_PROMPT.get();
        if (p <= 0 || TOKENS_CACHE.get() <= 0) return -1;
        return (int) Math.round(TOKENS_CACHE.get() * 100.0 / p);
    }
    private static final double DEFAULT_TEMPERATURE = 0.3;
    /** 单请求超时默认值（到响应头为止；流式正文由空闲看门狗兜底，见 chatTurnStream）。 */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);
    /** 可配置的单请求超时；慢速本地模型（如 60 tok/s）需要更大的值。 */
    private static volatile Duration requestTimeout = REQUEST_TIMEOUT;
    /** 流式空闲超时 — 上游保持连接但停发数据多久后关流（P1-4 看门狗）。 */
    private static final long STREAM_IDLE_TIMEOUT_MS = 120_000;
    /** 流式空闲看门狗调度器（daemon，单线程；任务每次调度即 30s 后检查一次）。 */
    private static final java.util.concurrent.ScheduledExecutorService STREAM_WATCHDOG =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "llm-stream-idle-watchdog");
            t.setDaemon(true);
            return t;
        });

    /**
     * 进程级 LLM 并发闸门（审计 2026-09）— Fast/Deep/Thinking 共享同一 API key 配额。
     * 无闸门时 DAG 的 7 分析师 fork 叠加并发诊断/批量必然 429 风暴；
     * 上限经 LLM_MAX_CONCURRENCY 配置（sysprop/env/config.json，默认 4，首建生效）。
     */
    private static volatile Semaphore llmGate;
    private static volatile int gatePermits;

    static void configureGate(int permits) {
        synchronized (HttpLlmClient.class) {
            if (gatePermits > 0) return;
            gatePermits = Math.max(1, Math.min(32, permits));
            llmGate = new Semaphore(gatePermits, true);
        }
    }

    static int gatePermits() { return gatePermits; }

    /** 配置单请求超时（秒）；<=0 回默认 120s，上限 3600s。诊断整跑预算仍可再截短。 */
    static void configureRequestTimeout(int seconds) {
        requestTimeout = seconds <= 0 ? REQUEST_TIMEOUT
            : Duration.ofSeconds(Math.min(3600, Math.max(1, seconds)));
    }

    /** 当前配置的单请求超时（无诊断 context 时 requestTimeoutForCurrentRun 返回它）。 */
    static Duration configuredRequestTimeout() { return requestTimeout; }

    private static Semaphore gate() {
        var g = llmGate;
        if (g != null) return g;
        synchronized (HttpLlmClient.class) {
            if (llmGate == null) {
                gatePermits = 4;
                llmGate = new Semaphore(4, true);
            }
            return llmGate;
        }
    }

    /** 单次上游发送的最大尝试数（含首次）。 */
    private static final int MAX_SEND_ATTEMPTS = 3;

    /** 上游非 200 分类异常 — 429/408/5xx 可退避重试；其余 4xx 是配置/请求错误，快速失败。 */
    static final class LlmStatusException extends IOException {
        final int status;
        final long retryAfterMs;   // -1 = 响应未提供

        LlmStatusException(int status, long retryAfterMs, String message) {
            super(message);
            this.status = status;
            this.retryAfterMs = retryAfterMs;
        }
    }

    static boolean isRetryableStatus(int s) {
        return s == 408 || s == 429 || s >= 500;
    }

    /** 过闸发送一次。睡眠/退避绝不在闸内。 */
/** protected 供测试子类脚本化（恢复循环等无 HTTP 桩不可测的路径）。 */
    protected Message sendAttempt(String body) throws IOException, InterruptedException {
        gate().acquire();
        try {
            return callRaw(body);
        } finally {
            gate().release();
        }
    }

    /** 状态分类退避 + 传输错误有限重试（指数退避 1s/2s + 抖动；Retry-After 优先，封顶 60s）。 */
    private Message callWithRetry(String body) throws IOException, InterruptedException {
        String diagId = com.jujin.harness.market.DiagnosticContext.getDiagnosisId();
        for (int attempt = 1; ; attempt++) {
            // 墙钟预算已到/已取消 → 不发起下一次（旧 run 超时后继续重试 5 分钟是真实事故）。
            if (DiagnosisRunGuard.aborted(diagId)) throw new IOException("diagnosis budget exhausted");
            try {
                return sendAttempt(body);
            } catch (LlmStatusException se) {
                if (DiagnosisRunGuard.aborted(diagId)) throw se;
                if (!isRetryableStatus(se.status) || attempt >= MAX_SEND_ATTEMPTS) throw se;
                LOG.warn("LLM HTTP {} — backing off (attempt {}/{})", se.status, attempt, MAX_SEND_ATTEMPTS);
                sleepBackoff(se.retryAfterMs, attempt, diagId);
            } catch (IOException io) {
                if (DiagnosisRunGuard.aborted(diagId)) throw io;
                if (attempt >= MAX_SEND_ATTEMPTS) throw io;
                LOG.warn("LLM transport error — retrying (attempt {}/{}): {}",
                    attempt, MAX_SEND_ATTEMPTS, io.getMessage());
                sleepBackoff(-1, attempt, diagId);
            }
        }
    }

    private static void sleepBackoff(long retryAfterMs, int attempt, String diagId) throws InterruptedException {
        long ms = retryAfterMs > 0
            ? Math.min(retryAfterMs, 60_000L)
            : (1000L << (attempt - 1)) + ThreadLocalRandom.current().nextLong(500);
        long remaining = DiagnosisRunGuard.remainingMillis(diagId);
        if (remaining != Long.MAX_VALUE) ms = Math.min(ms, remaining);
        Thread.sleep(ms);
    }

    /**
     * 当前 DAG run 的请求超时 = min(单请求 120s, 整跑剩余预算)。
     * 非诊断/未 arm 的调用返回原 REQUEST_TIMEOUT，不受影响。
     */
    private static Duration requestTimeoutForCurrentRun() {
        long remaining = DiagnosisRunGuard.remainingMillis(
            com.jujin.harness.market.DiagnosticContext.getDiagnosisId());
        Duration base = requestTimeout;
        if (remaining == Long.MAX_VALUE) return base;
        return Duration.ofMillis(Math.max(1, Math.min(base.toMillis(), remaining)));
    }

    private static void assertRunHasBudget() throws IOException {
        if (DiagnosisRunGuard.aborted(com.jujin.harness.market.DiagnosticContext.getDiagnosisId())) {
            throw new IOException("diagnosis budget exhausted");
        }
    }

    /** 运行时配置单一持有者（key/baseUrl/provider/模型/thinking 均可热更新）。 */
    private final LlmRuntimeConfig creds;
    /** 固定模型（测试/嵌入构造）；{@code null} 表示按 {@link #profile} 从运行时配置解析。 */
    private final String fixedModel;
    private final Profile profile;
    private final int maxTokens;
    private final boolean fixedThinking;
    /** Sampling temperature; ignored when thinking is enabled. */
    private final double temperature;
    private final HttpClient http;

    /** 当前生效模型：三档从运行时配置读（/setup 保存后即时生效）。 */
    String model() {
        if (profile == null) return fixedModel;
        return switch (profile) {
            case FAST -> creds.fastModel();
            case DEEP -> creds.deepModel();
            case THINKING -> creds.thinkingModel();
        };
    }

    /** 当前是否发送 reasoning 参数（thinking 档 + 供应商支持）。 */
    boolean thinkingEnabled() {
        return profile == null ? fixedThinking : profile == Profile.THINKING && creds.thinkingEnabled();
    }

    /** 配置指纹（网关+模型+预算+温度）——诊断缓存指纹消费，换配置必须换指纹。 */
    @Override public String identity() {
        return creds.baseUrl() + "|" + model() + "|" + maxTokens + "|"
            + thinkingEnabled() + "|" + temperature;
    }

    public HttpLlmClient(String apiKey, String baseUrl, String model, int maxTokens) {
        this(new LlmRuntimeConfig(apiKey, baseUrl, null, false), model, maxTokens, false, DEFAULT_TEMPERATURE);
    }

    /** 字符串参数兼容构造（测试/旧调用点）。 */
    HttpLlmClient(String apiKey, String baseUrl, String model, int maxTokens,
                  boolean thinking, double temperature) {
        this(new LlmRuntimeConfig(apiKey, baseUrl, null, false), model, maxTokens, thinking, temperature);
    }

    HttpLlmClient(
        LlmRuntimeConfig creds,
        String model, int maxTokens, boolean thinking
    ) {
        this(creds, model, maxTokens, thinking, DEFAULT_TEMPERATURE);
    }

    HttpLlmClient(
        LlmRuntimeConfig creds,
        String model, int maxTokens, boolean thinking, double temperature
    ) {
        this.creds = creds;
        this.fixedModel = model;
        this.profile = null;
        this.maxTokens = maxTokens;
        this.fixedThinking = thinking;
        this.temperature = temperature;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    /** 运行时档位构造：模型/thinking 每次请求从 {@link LlmRuntimeConfig} 解析。 */
    HttpLlmClient(
        LlmRuntimeConfig creds,
        Profile profile, int maxTokens, double temperature
    ) {
        this.creds = creds;
        this.fixedModel = null;
        this.profile = profile;
        this.maxTokens = maxTokens;
        this.fixedThinking = false;
        this.temperature = temperature;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .build();
    }

    @Override
    public JsonObject chatStructured(String systemPrompt, String userMessage)
        throws IOException, InterruptedException {
        return call(buildBody(systemPrompt, userMessage));
    }

    @Override
    public JsonObject chatWithTools(
        String systemPrompt,
        String userMessage,
        List<com.jujin.harness.agent.tool.ToolDef> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        if (tools == null || tools.isEmpty()) return chatStructured(systemPrompt, userMessage);

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        messages.add(Map.of("role", "user", "content", userMessage));
        return runToolLoop(messages, tools, executor, maxTurns);
    }


    /**
     * 工具循环主体 — chatWithTools（固定圈数场景：DAG manager/PM 编排；自由循环已迁 AgentRunner）
     * 共用。挂起时把到挂起点为止的完整对话 + 原 tool_call id 抛给上层，
     * 恢复后从该状态续跑（复用原 call id，不重播已完成轮次）。
     */
    @Override
    public TurnReply chatTurn(List<Map<String, Object>> messages,
                              List<com.jujin.harness.agent.tool.ToolDef> tools)
        throws IOException, InterruptedException {
        var body = buildBodyWithTools(messages, tools);
        var resp = callWithRetry(body);
        return new TurnReply(resp.getString("content"), extractToolCalls(resp),
            resp.raw().get("tool_calls"), parseUsage(resp.raw().get("usage")));
    }

    /**
     * usage → LlmUsage。缓存命中两个来源：DeepSeek 顶层 prompt_cache_hit_tokens；
     * 其他网关（MiMo 实测）嵌在 prompt_tokens_details.cached_tokens。
     */
    private static com.jujin.harness.agent.runner.LlmUsage parseUsage(Object usageRaw) {
        if (!(usageRaw instanceof JsonObject u)) return null;
        Long prompt = asLong(u.get("prompt_tokens"));
        Long completion = asLong(u.get("completion_tokens"));
        if (prompt == null || completion == null) return null;
        Long hit = asLong(u.get("prompt_cache_hit_tokens"));
        if (hit == null) {
            var details = u.get("prompt_tokens_details");
            if (details instanceof JsonObject d) hit = asLong(d.get("cached_tokens"));
        }
        return new com.jujin.harness.agent.runner.LlmUsage(prompt, hit != null ? hit : -1, completion);
    }

    /** 缓存命中 token 抽取（双来源，非流式 usage 块用；无命中/网关不报 → 0）。 */
    private static long cacheHitOf(JsonObject u) {
        Long hit = asLong(u.get("prompt_cache_hit_tokens"));
        if (hit == null) {
            var details = u.get("prompt_tokens_details");
            if (details instanceof JsonObject d) hit = asLong(d.get("cached_tokens"));
        }
        return hit != null && hit > 0 ? hit : 0;
    }

    private static Long asLong(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    /**
     * 流式单轮 — 网关 stream:true SSE（答案 token 级流式，2026-11-14）。
     * delta 逐段回调（content 增量）；tool_calls 按 index 增量重组（id/name/arguments
     * 分片拼接）。与 {@link #chatTurn} 的差异：不走 callWithRetry——delta 已外发后
     * 重试会重复输出，故单次尝试（传输失败上抛 IOException，调用方走失败路径）。
     *
     * <p>超时两层（审计 2026-11-18 P1-4）：① request timeout 只罩"到响应头"——网关
     * 收流前挂死不会永久占闸门；② 空闲看门狗罩"读中途停摆"——上游保持连接不发数据时
     * readLine 不再无限阻塞，超时关流，许可随 finally 归还。此前一次挂住的流即可
     * 永久吃掉 1/4 进程级并发闸门，4 个挂住的流 = 全进程 LLM 死锁。
     */
    @Override
    public TurnReply chatTurnStream(List<Map<String, Object>> messages,
                                    List<com.jujin.harness.agent.tool.ToolDef> tools,
                                    java.util.function.Consumer<String> onDelta)
        throws IOException, InterruptedException {
        var body = buildBodyMapWithTools(messages, tools);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));   // usage 观测面（400 → 去参重试）
        var req = HttpRequest.newBuilder()
            .uri(URI.create(creds.baseUrl() + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + creds.apiKey())
            .timeout(requestTimeoutForCurrentRun())
            .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
            .build();
        gate().acquire();
        // 许可安全（轮次 3 修复 H1）：acquire 后 openStream 的任何失败路径都必须
        // 归还许可——此前 429/5xx/IO/中断直接抛出会永久泄漏许可，泄漏满 4 次
        // 全进程 LLM 死锁
        java.io.InputStream stream;
        try {
            try {
                stream = openStream(req);
            } catch (LlmStatusException se) {
                if (se.status != 400) throw se;
                // 异构网关不认识 stream_options → 去参重试一次（usage 缺失，前端隐藏徽标）
                LOG.warn("stream_options 被网关拒绝（400）— 去参重试一次");
                body.remove("stream_options");
                var req2 = HttpRequest.newBuilder()
                    .uri(URI.create(creds.baseUrl() + "/chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + creds.apiKey())
                    .timeout(requestTimeoutForCurrentRun())
                    .POST(HttpRequest.BodyPublishers.ofString(JsonUtils.toJson(body)))
                    .build();
                stream = openStream(req2);
            }
        } catch (IOException | RuntimeException | Error e) {
            gate().release();
            throw e;
        } catch (InterruptedException ie) {
            gate().release();
            throw ie;
        }
        try {
            var content = new StringBuilder();
            var tcIds = new LinkedHashMap<Integer, String>();
            var tcNames = new LinkedHashMap<Integer, String>();
            var tcArgs = new LinkedHashMap<Integer, String>();
            // 流中断收口（chat-demo interrupted 语义对标）：已收 finish_reason /
            // [DONE] 后连接断掉 = 内容完整，按完成结算而非失败
            String finishReason = null;
            boolean sawDone = false;
            com.jujin.harness.agent.runner.LlmUsage usage = null;
            // 空闲看门狗（P1-4）：readLine 是无限阻塞读——上游挂住连接不发数据时，
            // 本调用永久持有并发闸门许可。看门狗每 30s 检查一次最近数据时间，
            // 超时强关流 → readLine 抛 IOException → finally 归还许可。
            var lastData = new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
            final java.io.InputStream streamF = stream;
            var idleTask = STREAM_WATCHDOG.scheduleAtFixedRate(() -> {
                if (System.currentTimeMillis() - lastData.get() > STREAM_IDLE_TIMEOUT_MS) {
                    LOG.warn("LLM stream idle > {}ms — watchdog closing stream", STREAM_IDLE_TIMEOUT_MS);
                    try { streamF.close(); } catch (IOException ignored) { }
                }
            }, 30, 30, java.util.concurrent.TimeUnit.SECONDS);
            try (var reader = new BufferedReader(
                    new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastData.set(System.currentTimeMillis());
                    if (!line.startsWith("data:")) continue;
                    String payload = line.substring(5).strip();
                    if (payload.equals("[DONE]")) { sawDone = true; break; }
                    JsonObject chunk = JsonUtils.parseObject(payload);
                    if (chunk == null) continue;
                    // usage 帧（include_usage 时 choices 为空）先于 choices 守卫解析
                    var u = chunk.getObject("usage");
                    if (u != null) {
                        usage = parseUsage(u);
                        // 流式路径此前不计入进程级 token 静态账（观测盲区）——补齐，
                        // 与非流式 :usage 块同口径（cacheHitRate 的分母必须含流式）
                        if (usage != null && usage.known()) {
                            TOKENS_PROMPT.addAndGet(usage.promptTokens());
                            TOKENS_COMPLETION.addAndGet(usage.completionTokens());
                            TOKENS_CACHE.addAndGet(Math.max(0, usage.cacheHitTokens()));
                        }
                        LOG.info("[stream-usage] parsed={} raw={}", usage, u);
                    }
                    var choices = chunk.getArray("choices");
                    if (choices == null || choices.isEmpty()) continue;
                    var choice0 = choices.getObject(0);
                    String fr = choice0.getString("finish_reason");
                    if (fr != null && !fr.isEmpty()) finishReason = fr;
                    var delta = choice0.getObject("delta");
                    if (delta == null) continue;
                    String d = delta.getString("content");
                    if (d != null && !d.isEmpty()) {
                        content.append(d);
                        if (onDelta != null) onDelta.accept(d);
                    }
                    var tcs = delta.getArray("tool_calls");
                    if (tcs != null) {
                        for (int i = 0; i < tcs.size(); i++) {
                            var tc = tcs.getObject(i);
                            Integer idx = tc.getInt("index") != null ? tc.getInt("index") : i;
                            String id = tc.getString("id");
                            if (id != null && !id.isEmpty()) tcIds.put(idx, id);
                            var fn = tc.getObject("function");
                            if (fn == null) continue;
                            String n = fn.getString("name");
                            if (n != null && !n.isEmpty())
                                tcNames.merge(idx, n, String::concat);
                            String arg = fn.getString("arguments");
                            if (arg != null) tcArgs.merge(idx, arg, String::concat);
                        }
                    }
                }
            } catch (java.io.IOException readEx) {
                if (finishReason == null && !sawDone) throw readEx;   // 未到结束信号的断流 = 真失败
                LOG.warn("流在读到结束信号后中断（finish_reason={}）— 按完成收口", finishReason);
            } finally {
                idleTask.cancel(false);
            }
            // 按 index 重组 tool_calls（原样形状透传给 assistant 消息——runToolLoop 同款防兼容坑）
            var idxs = new java.util.TreeSet<Integer>();
            idxs.addAll(tcIds.keySet());
            idxs.addAll(tcNames.keySet());
            idxs.addAll(tcArgs.keySet());
            var calls = new ArrayList<ToolCall>();
            var rawCalls = new ArrayList<Map<String, Object>>();
            for (Integer idx : idxs) {
                String id = tcIds.getOrDefault(idx, "call_" + idx);
                String name = tcNames.getOrDefault(idx, "");
                String argsJson = tcArgs.getOrDefault(idx, "{}");
                JsonObject parsed = JsonUtils.parseObject(argsJson);
                calls.add(new ToolCall(
                    id, name, parsed != null ? parsed : JsonUtils.parseObject("{}")));
                var fn = new LinkedHashMap<String, Object>();
                fn.put("name", name);
                fn.put("arguments", argsJson);
                var raw = new LinkedHashMap<String, Object>();
                raw.put("id", id);
                raw.put("type", "function");
                raw.put("function", fn);
                rawCalls.add(raw);
            }
            String text = content.isEmpty() ? null : content.toString();
            return new TurnReply(text, calls, rawCalls.isEmpty() ? null : rawCalls, usage);
        } finally {
            gate().release();
        }
    }

    /** 发起流式请求并返回 2xx 响应体；非 2xx 读尽错误体后抛 LlmStatusException。 */
    private java.io.InputStream openStream(HttpRequest req) throws IOException, InterruptedException {
        var resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
        if (resp.statusCode() != 200) {
            String err = new String(resp.body().readAllBytes(), StandardCharsets.UTF_8);
            throw new LlmStatusException(resp.statusCode(), -1,
                "LLM stream error " + resp.statusCode() + ": " + snippet(err));
        }
        return resp.body();
    }

    private JsonObject runToolLoop(
        List<Map<String, Object>> messages,
        List<com.jujin.harness.agent.tool.ToolDef> tools,
        ToolExecutor executor,
        int maxTurns
    ) throws IOException, InterruptedException {
        for (int round = 0; round < maxTurns; round++) {
            var body = buildBodyWithTools(messages, tools);
            var resp = callWithRetry(body);
            var toolCalls = extractToolCalls(resp);
            if (toolCalls.isEmpty()) {
                String content = resp.getString("content");
                if (content != null && !content.isBlank()) {
                    JsonObject r = parseJsonSafely(content);
                    // 网关可能把上游原始响应体嵌进 content（实测 MiMo 网关偶发回
                    // gpt-* 的完整响应 JSON）——那不是答案，按纯文本回给上层
                    if (!r.isEmpty() && r.get("choices") == null) return r;
                    return JsonUtils.parseObject("{\"reply\":" + JsonUtils.toJson(content) + "}");
                }
                break;
            }
            var asstMsg = new LinkedHashMap<String, Object>();
            asstMsg.put("role", "assistant");
            asstMsg.put("tool_calls", resp.raw().get("tool_calls"));
            messages.add(asstMsg);
            for (var tc : toolCalls) {
                String result;
                try {
                    result = executor.execute(tc.name(), tc.args());
                } catch (com.jujin.harness.agent.tool.ToolRuntime.AbortedException e) {
                    throw e;   // 守卫 HARD 判定 — 终止整轮循环，不得吞成工具消息
                } catch (com.jujin.harness.agent.tool.ToolRuntime.PendingApprovalException pend) {
                    // HITL 挂起 — 带完整对话状态抛出（最后一条 = 含本 tool_calls 的 assistant 消息）
                    throw new com.jujin.harness.diagnosis.LlmClient.ChatSuspendedException(new ArrayList<>(messages),
                        tc.id(), tc.name(), tc.args(), pend);
                } catch (Exception e) {
                    result = "Error: " + e.getMessage();
                }
                messages.add(Map.of("role", "tool", "tool_call_id", tc.id(), "content", result != null ? result : ""));
            }
        }
        messages.add(Map.of("role", "user", "content",
            "Now respond directly to the user. If you called tools, summarize the result. Keep it brief and in Chinese."));
        var body = buildBodyFinal(messages);
        var resp = callWithRetry(body);
        String content = resp.getString("content");
        if (content == null) return JsonUtils.parseObject("{}");
        JsonObject r = parseJsonSafely(content);
        if (r.isEmpty() && !content.isBlank()) {
            return JsonUtils.parseObject("{\"reply\":" + JsonUtils.toJson(content) + "}");
        }
        return r;
    }

    // ═══════════════════════════════════════════════════════════
    // 私有 — HTTP 调用 / JSON 解析
    // ═══════════════════════════════════════════════════════════

    private JsonObject call(String body) throws IOException, InterruptedException {
        var resp = callWithRetry(body);
        String content = resp.getString("content");
        if (content == null || content.isBlank()) {
            // 模型偶发空回包 — bounded single retry (token cost only on flake).
            // Other IOExceptions (HTTP errors, empty choices) fail fast by design.
            LOG.debug("LLM empty content, retrying once (model={})", model());
            resp = callWithRetry(body);
            content = resp.getString("content");
            if (content == null || content.isBlank()) throw new IOException("LLM returned empty content");
        }
        JsonObject parsed = parseJsonSafely(content);
        // 审计修复 2026-09：不可解析输出绝不可伪装成"成功但字段缺失"的默认决策
        // （旧行为返回空对象 → PM 静默 HOLD/50、plan/trader 拿默认值，全链路无失败标记）。
        if (parsed.isEmpty()) {
            throw new IOException("LLM output is not parseable JSON: " + snippet(content));
        }
        return parsed;
    }

    static String snippet(String s) {
        if (s == null) return "";
        return s.substring(0, Math.min(300, s.length()));
    }

    private Message callRaw(String body) throws IOException, InterruptedException {
        assertRunHasBudget();
        var req = HttpRequest.newBuilder()
            .uri(URI.create(creds.baseUrl() + "/chat/completions"))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + creds.apiKey())
            .timeout(requestTimeoutForCurrentRun())
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            long retryAfterMs = -1;
            var header = resp.headers().firstValue("Retry-After").orElse(null);
            if (header != null) {
                try { retryAfterMs = Long.parseLong(header.trim()) * 1000L; }
                catch (NumberFormatException ignored) { /* HTTP-date 形式不解析，退回指数退避 */ }
            }
            throw new LlmStatusException(resp.statusCode(), retryAfterMs,
                "LLM API error " + resp.statusCode() + ": "
                    + resp.body().substring(0, Math.min(500, resp.body().length())));
        }
        JsonObject json = JsonUtils.parseObject(resp.body());
        JsonArray choices = json != null ? json.getArray("choices") : null;
        if (choices == null || choices.isEmpty()) throw new IOException("LLM returned empty choices");
        // Token accounting — without it, diagnosis cost is invisible and any claim
        // about making the pipeline cheaper cannot be checked.
        JsonObject usage = json.getObject("usage");
        if (usage != null) {
            Object pt = usage.get("prompt_tokens");
            Object ct = usage.get("completion_tokens");
            if (pt != null || ct != null) {
                LOG.info("[token] model={} prompt={} completion={}", model(), pt, ct);
                long pv = pt instanceof Number n ? n.longValue() : 0;
                long cv = ct instanceof Number n ? n.longValue() : 0;
                TOKENS_PROMPT.addAndGet(pv);
                TOKENS_COMPLETION.addAndGet(cv);
                TOKENS_CACHE.addAndGet(cacheHitOf(usage));
                creditRunTokens(pv, cv);
            }
        }
        JsonObject choice = choices.getObject(0);
        JsonObject msg = choice.getObject("message");
        if (msg == null) throw new IOException("LLM response missing message");
        String finish = choice.getString("finish_reason");
        if ("length".equals(finish)) {
            // Output hit max_tokens: the JSON is cut mid-string — a truncated response
            // is NOT a valid decision. Fail loudly (audit 2026-09: silent defaults turned
            // truncation into a fake green HOLD). Raise LLM_FAST_MAX_TOKENS or shorten
            // the expected output if this fires in production.
            throw new IOException("LLM output truncated at max_tokens=" + maxTokens
                + " (model=" + model() + ") — incomplete response rejected");
        }
        return new Message(msg);
    }

    static JsonObject parseJsonSafely(String content) {
        if (content == null || content.isBlank()) return JsonUtils.parseObject("{}");
        String raw = content.strip();
        if (raw.startsWith("```")) {
            int nl = raw.indexOf('\n');
            if (nl > 0) raw = raw.substring(nl);
            int end = raw.lastIndexOf("```");
            if (end > 0) raw = raw.substring(0, end);
            raw = raw.strip();
        }
        try {
            return JsonUtils.parseObject(raw);
        } catch (Exception e) {
            try {
                raw = sanitizeJsonStrings(raw);
                return JsonUtils.parseObject(raw);
            } catch (Exception e2) {
                // 最后兜底: 提取首个平衡 {...} 前缀再解析 — 模型在闭合括号后追加
                // 零星文本(markdown 围栏残片/句号)是高频畸形态, 前 2359 字符完全合法
                // 却曾被整体判死(政策面"读取错误"的真实根因, 联调 2026-09)。
                JsonObject salvaged = extractFirstObject(raw);
                if (salvaged != null && !salvaged.isEmpty()) {
                    LOG.info("parseJsonSafely salvaged balanced prefix from rawLen={}", content.length());
                    return salvaged;
                }
                LOG.warn("parseJsonSafely both attempts failed rawLen={} firstErr={} secondErr={} rawHead={} rawTail={}",
                    content.length(), e.getMessage(), e2.getMessage(),
                    content.substring(0, Math.min(500, content.length())),
                    content.substring(Math.max(0, content.length() - 200)));
                return JsonUtils.parseObject("{}");
            }
        }
    }

    /** 扫描首个平衡的 JSON 对象(字符串/转义感知); 解析失败或不闭合返回 null。 */
    static JsonObject extractFirstObject(String s) {
        if (s == null) return null;
        int start = s.indexOf('{');
        if (start < 0) return null;
        int depth = 0;
        boolean inStr = false;
        boolean esc = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (esc) { esc = false; }
                else if (c == '\\') { esc = true; }
                else if (c == '"') { inStr = false; }
                continue;
            }
            if (c == '"') { inStr = true; }
            else if (c == '{') { depth++; }
            else if (c == '}') {
                depth--;
                if (depth == 0) {
                    try {
                        return JsonUtils.parseObject(s.substring(start, i + 1));
                    } catch (Exception e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static String sanitizeJsonStrings(String json) {
        StringBuilder out = new StringBuilder();
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"' && (i == 0 || json.charAt(i - 1) != '\\')) {
                if (inString) {
                    int peek = i + 1;
                    while (peek < json.length() && Character.isWhitespace(json.charAt(peek))) peek++;
                    if (peek < json.length()) {
                        char after = json.charAt(peek);
                        if (after == ':' || after == ',' || after == '}' || after == ']') {
                            inString = false;
                            out.append(c);
                        } else {
                            out.append("\\\"");
                        }
                    } else {
                        out.append("\\\"");
                    }
                } else {
                    inString = true;
                    out.append(c);
                }
            } else if (inString && c == '\\' && i + 1 < json.length()) {
                char next = json.charAt(i + 1);
                if (next == '"' || next == '\\' || next == '/' || next == 'b' || next == 'f' ||
                    next == 'n' || next == 'r' || next == 't' || next == 'u') {
                    out.append('\\').append(next);
                } else {
                    out.append(next);
                }
                i++;
            } else if (inString && c < 0x20) {
                out.append(c == '\n' ? "\\n" : c == '\r' ? "\\r" : c == '\t' ? "\\t" : "");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** 包私有供测试脚本子类构造。 */
    record Message(JsonObject raw) {
        String getString(String key) { return raw != null ? raw.getString(key) : null; }
    }

    private static List<ToolCall> extractToolCalls(Message msg) {
        var calls = new ArrayList<ToolCall>();
        JsonArray arr = msg.raw().getArray("tool_calls");
        if (arr != null) {
            for (int i = 0; i < arr.size(); i++) {
                JsonObject tc = arr.getObject(i);
                if (tc == null) continue;
                String id = tc.getString("id");
                JsonObject fn = tc.getObject("function");
                if (fn == null) continue;
                String name = fn.getString("name");
                String argsStr = fn.getString("arguments");
                JsonObject args = argsStr != null ? JsonUtils.parseObject(argsStr) : JsonUtils.parseObject("{}");
                calls.add(new ToolCall(id, name, args));
            }
            if (!calls.isEmpty()) return calls;
        }
        // 文本内嵌兜底 — 部分模型/网关把 tool_calls 以 JSON 文本吐在 content 里
        // （实测 MiMo 网关代理 gpt-* 时偶发）。识别 {"tool_calls":[{name|function...}]}
        // 形态并转换为真实调用；限长防误伤把正常长文当调用。
        String content = msg.getString("content");
        if (content != null && content.length() <= 2_000
                && content.strip().startsWith("{") && content.contains("\"tool_calls\"")) {
            try {
                JsonObject parsed = JsonUtils.parseObject(content);
                JsonArray inner = parsed != null ? parsed.getArray("tool_calls") : null;
                if (inner != null) {
                    for (int i = 0; i < inner.size(); i++) {
                        JsonObject tc = inner.getObject(i);
                        if (tc == null) continue;
                        String name = tc.getString("name");
                        if (name == null && tc.getObject("function") != null) {
                            name = tc.getObject("function").getString("name");
                            JsonObject fa = tc.getObject("function").getObject("arguments");
                            calls.add(new ToolCall("embed_" + i, name,
                                fa != null ? fa : JsonUtils.parseObject("{}")));
                            continue;
                        }
                        Object a = tc.get("arguments");
                        JsonObject args = a instanceof JsonObject ao ? ao
                            : a instanceof String as && !as.isBlank()
                                ? JsonUtils.parseObject(as) : JsonUtils.parseObject("{}");
                        calls.add(new ToolCall("embed_" + i, name, args));
                    }
                }
            } catch (Exception ignored) {
                // 不是工具 JSON 就按普通文本处理
            }
        }
        return calls;
    }

    private String buildBody(String systemPrompt, String userMessage) {
        return buildBodyWithTools(List.of(
            Map.of("role", "system", "content", systemPrompt),
            Map.of("role", "user", "content", userMessage)), null);
    }

    private String buildBodyFinal(List<Map<String, Object>> messages) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        body.put("messages", messages);
        body.put("response_format", Map.of("type", "json_object"));
        if (thinkingEnabled()) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", temperature);
        }
        body.put("max_tokens", maxTokens);
        return JsonUtils.toJson(body);
    }

    private String buildBodyWithTools(List<Map<String, Object>> messages,
                                      List<com.jujin.harness.agent.tool.ToolDef> tools) {
        Map<String, Object> body = buildBodyMapWithTools(messages, tools);
        try {
            return JsonUtils.toJson(body);
        } catch (RuntimeException e) {
            LOG.warn("buildBody stringify failed model={} msgCount={} msg0Len={} error={}",
                model(), messages.size(),
                !messages.isEmpty() ? String.valueOf(messages.get(0).get("content")).length() : 0,
                e.toString());
            throw e;
        }
    }

    /** 请求体 Map（流式版在调用方补 stream:true 后自行序列化）。 */
    private Map<String, Object> buildBodyMapWithTools(List<Map<String, Object>> messages,
                                                      List<com.jujin.harness.agent.tool.ToolDef> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model());
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            var toolDefs = new ArrayList<Map<String, Object>>();
            for (var t : tools) {
                toolDefs.add(Map.of("type", "function", "function",
                    Map.of("name", t.name(), "description", t.description(),
                        "parameters", t.inputSchemaMap())));
            }
            body.put("tools", toolDefs);
        } else {
            body.put("response_format", Map.of("type", "json_object"));
        }
        if (thinkingEnabled()) {
            body.put("thinking", Map.of("type", "enabled"));
            body.put("reasoning_effort", "high");
        } else {
            body.put("temperature", temperature);
        }
        body.put("max_tokens", maxTokens);
        return body;
    }

    @Override
    public String toString() {
        String key = creds.apiKey();
        String masked = key != null && key.length() > 4
            ? "…" + key.substring(key.length() - 4) : "null";
        return "HttpLlmClient{model='" + model() + "', apiKey='" + masked + "'}";
    }

    // ═══════════════════════════════════════════════════════════
    // IoC 注入子类（包内可见，DiagnosisModule 直接引用）
    // ═══════════════════════════════════════════════════════════

    /**
     * LLM 客户端档位 — 三个子类的唯一差异（默认模型 / token 预算 / thinking 开关）。
     *
     * <p>此前三个子类各写一份"读 4-6 个 @Symbol → 兜底 → super(...) →
     * configureGate"样板（审计 2026-11-15：纯参数外壳）。收敛为枚举后，
     * 子类只剩一个构造器调用，口径集中在此处。
     */
    enum Profile {
        /** 7 analysts + debate/risk + trader：16K，reasoning 计入预算（实测峰值 6.4k）。 */
        FAST(com.jujin.harness.kernel.config.LlmProviders.DEFAULT_FAST_MODEL, 16384, false),
        /** plan / catalyst / observer / neutral referee：16K。 */
        DEEP(com.jujin.harness.kernel.config.LlmProviders.DEFAULT_DEEP_MODEL, 16384, false),
        /** PM 最终决策：32K + reasoning（8192 时实测 finish_reason=length 静默降级）。 */
        THINKING(com.jujin.harness.kernel.config.LlmProviders.DEFAULT_DEEP_MODEL, 32768, true);

        final String defaultModel;
        final int defaultMaxTokens;
        final boolean thinking;

        Profile(String defaultModel, int defaultMaxTokens, boolean thinking) {
            this.defaultModel = defaultModel;
            this.defaultMaxTokens = defaultMaxTokens;
            this.thinking = thinking;
        }
    }

    static final String DEFAULT_BASE_URL = com.jujin.harness.kernel.config.LlmProviders.DEFAULT_BASE_URL;

    /** 档位默认值解析（子类构造器内联调用——单次构造，不产生临时实例）。 */
    static String resolveBaseUrl(String baseUrl) {
        return isBlank(baseUrl) ? DEFAULT_BASE_URL : baseUrl;
    }
    static String resolveModel(String model, Profile p) {
        return isBlank(model) ? p.defaultModel : model;
    }
    static int resolveMaxTokens(int maxTokens, Profile p) {
        return maxTokens > 0 ? maxTokens : p.defaultMaxTokens;
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }

    /** fast 档 — analysts / debate / risk / trader。 */
    public static final class FastLlmClient extends HttpLlmClient {
        @Inject
        FastLlmClient(
            LlmRuntimeConfig creds,
            @Symbol("${LLM_FAST_MODEL:" + com.jujin.harness.kernel.config.LlmProviders.DEFAULT_FAST_MODEL + "}") String model,
            @Symbol("${LLM_FAST_TEMPERATURE:0.4}") double temperature,
            @Symbol("${LLM_FAST_MAX_TOKENS:16384}") int maxTokens,
            @Symbol("${LLM_MAX_CONCURRENCY:4}") int maxConcurrency,
            @Symbol("${LLM_REQUEST_TIMEOUT_SECONDS:120}") int requestTimeoutSeconds
        ) {
            super(creds, Profile.FAST, resolveMaxTokens(maxTokens, Profile.FAST), temperature);
            configureGate(maxConcurrency);
            configureRequestTimeout(requestTimeoutSeconds);
        }
    }

    /** deep 档 — plan / catalyst / observer / neutral。 */
    public static final class DeepLlmClient extends HttpLlmClient {
        @Inject
        DeepLlmClient(
            LlmRuntimeConfig creds,
            @Symbol("${LLM_DEEP_MODEL:" + com.jujin.harness.kernel.config.LlmProviders.DEFAULT_DEEP_MODEL + "}") String model,
            @Symbol("${LLM_DEEP_MAX_TOKENS:16384}") int maxTokens,
            @Symbol("${LLM_MAX_CONCURRENCY:4}") int maxConcurrency,
            @Symbol("${LLM_REQUEST_TIMEOUT_SECONDS:120}") int requestTimeoutSeconds
        ) {
            super(creds, Profile.DEEP, resolveMaxTokens(maxTokens, Profile.DEEP), DEFAULT_TEMPERATURE);
            configureGate(maxConcurrency);
            configureRequestTimeout(requestTimeoutSeconds);
        }
    }

    /** thinking 档 — PM 最终决策。 */
    public static final class ThinkingLlmClient extends HttpLlmClient {
        @Inject
        ThinkingLlmClient(
            LlmRuntimeConfig creds,
            @Symbol("${LLM_DEEP_MODEL:" + com.jujin.harness.kernel.config.LlmProviders.DEFAULT_DEEP_MODEL + "}") String model,
            @Symbol("${LLM_THINKING_MAX_TOKENS:32768}") int maxTokens,
            @Symbol("${LLM_MAX_CONCURRENCY:4}") int maxConcurrency,
            @Symbol("${LLM_REQUEST_TIMEOUT_SECONDS:120}") int requestTimeoutSeconds
        ) {
            super(creds, Profile.THINKING, resolveMaxTokens(maxTokens, Profile.THINKING), DEFAULT_TEMPERATURE);
            configureGate(maxConcurrency);
            configureRequestTimeout(requestTimeoutSeconds);
        }
    }
}
