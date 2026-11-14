package com.jujin.harness.chat;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.market.memory.MemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 会话收尾巩固 L1（memory-design §3 M2）——把"对话 → 长期记忆"从模型自觉变成管线。
 *
 * <p><b>提炼器</b>：fast model 读本轮对话 → 结构化提取
 * {@code {preferences, facts, conclusions}}——提示词强制保守（只提取可复用的持久信息，
 * 寒暄/过程性内容一律丢弃）；落桶：preferences/facts → user（per-account 永久），
 * conclusions → digest（7d 自然过期）。会话打 digested sidecar 标记（幂等——
 * 失败不标记，下次触发重试；key 稳定 + INSERT OR REPLACE 防部分失败重复堆积）。
 *
 * <p><b>触发</b>：① 会话清空前（ChatAgent.clearSession——文件即将删除，最后机会）；
 * ② 闲置扫荡（{@link #consolidateIdle}，调度 auto_reflect 06:00 承担——心跳盘后
 * 触发不走：SessionConsolidator 驻 app/chat，跨模块依赖方向不允）。手动 clear 前
 * 的会话文件即将删除，是提炼的最后机会。
 *
 * <p><b>L2 升格</b>（{@link #upgradeDigests}）：扫近 24h digest → 跨会话模式识别 →
 * 升格 pattern（harness 域）。放量护栏：提炼保守 + 每会话 ≤{@link #MAX_EXTRACT}
 * 条 + key 稳定去重 + M1 排序兜底（低分噪声自然沉底）。
 *
 * <p>userId → account 映射：chat 默认用户 {@link ChatAgent#DEFAULT_USER_ID}("local")
 * 对应账户 {@code default}（chat 用户 id 与 account id 当前唯一接线点，多账户时在此扩展）。
 */
public final class SessionConsolidator {

    private static final Logger LOG = LoggerFactory.getLogger(SessionConsolidator.class);

    /** 每会话提炼条数上限（放量护栏 ②）。 */
    public static final int MAX_EXTRACT = 5;
    /** 少于此消息数的会话不提炼（寒暄不值得烧 LLM）。 */
    public static final int MIN_MESSAGES = 4;
    /** L2 单次升格上限。 */
    public static final int MAX_UPGRADE = 3;

    private final ChatSessionStore sessions;
    private final MemoryStore memories;
    private final LlmClient fast;

    @Inject
    public SessionConsolidator(ChatSessionStore sessions, MemoryStore memories,
                               @Inject("fast") LlmClient fast) {
        this.sessions = sessions;
        this.memories = memories;
        this.fast = fast;
    }

    /** userId → account（唯一接线点）。 */
    static String accountOf(String userId) {
        return ChatAgent.DEFAULT_USER_ID.equals(userId) ? "default"
            : (userId != null && !userId.isBlank() ? userId : "default");
    }

    // ── L1：单会话提炼 ──────────────────────────────────────

    /**
     * 提炼一个会话（幂等：已 digested / 消息过少 → 0）。
     *
     * @return 写入记忆条数（0 = 无可提取或已处理）
     */
    public int consolidate(String sessionId) {
        if (sessionId == null) return 0;
        String watermark = sessions.digestedWatermark(sessionId);
        List<ChatMessage> all;
        var live = sessions.getMessages(sessionId);
        if (live == null) return 0;
        synchronized (live) {
            all = new java.util.ArrayList<>(live);   // 快照防 CME（审计 P1：并发 addMessage）
        }
        if (all.size() < MIN_MESSAGES) return 0;
        // 只取水位之后的新消息（水位解析失败按"从未提炼"处理——可重试而非永久卡死）
        Instant watermarkTs = null;
        if (watermark != null && !watermark.isBlank()) {
            try { watermarkTs = Instant.parse(watermark); }
            catch (Exception e) { LOG.warn("水位线损坏（{}），按从未提炼处理: {}", watermark, e.getMessage()); }
        }
        final Instant watermarkFinal = watermarkTs;   // lambda 捕获需 effectively final
        List<ChatMessage> messages = all.stream()
            .filter(m -> watermarkFinal == null
                || m.timestamp().atZone(java.time.ZoneId.systemDefault()).toInstant()
                    .isAfter(watermarkFinal))
            .toList();
        if (messages.isEmpty()) return 0;
        String userId = sessions.userIdOf(sessionId);
        if (userId == null) userId = "local";
        String account = accountOf(userId);

        // transcript 保尾弃头（审计 P2-4：偏好通常在会话后段）
        var transcript = new StringBuilder();
        for (var m : messages) {
            String c = m.content() != null ? m.content() : "";
            transcript.append(m.role()).append(": ").append(c, 0, Math.min(c.length(), 400)).append('\n');
        }
        if (transcript.length() > 6000)
            transcript.delete(0, transcript.length() - 6000);

        var extraction = extract(transcript.toString());
        if (extraction == null) return 0;   // LLM 失败：不推进水位，下次触发重试
        int written = 0, failed = 0;
        // ① 会话级 digest（结论/背景，7d 自然过期——上下文回收用）
        if (!extraction.conclusions().isBlank()) {
            if (memories.write("digest", "sess_digest_" + sessionId,
                    "会话结论 " + sessionId.substring(0, Math.min(8, sessionId.length())),
                    extraction.conclusions(), 4, null)) written++;
            else failed++;
        }
        // ② preferences/facts → user（per-account 永久）
        for (var e : extraction.preferences()) {
            if (memories.write(account, "user", "user_pref_" + e.slug(),
                    e.title(), e.content(), 7, null)) written++;
            else failed++;
        }
        for (var e : extraction.facts()) {
            if (memories.write(account, "user", "user_fact_" + e.slug(),
                    e.title(), e.content(), 6, null)) written++;
            else failed++;
        }
        // ③ stockFacts → stock（个股认知，30d TTL；按 ticker 检索命中——
        //    诊断/对话的 query 就是代码或股票名。附件数据讨论由此沉淀。
        for (var e : extraction.stockFacts()) {
            if (memories.write(account, "stock", "stock_fact_" + e.slug(),
                    e.title(), e.content(), 5, null)) written++;
            else failed++;
        }
        // 水位推进仅在全部写入成功时（审计 P2-5：写失败还标记 = 数据永久丢失）
        if (failed > 0 && written == 0) {
            LOG.warn("Session {} consolidation writes all failed ({}), watermark not advanced", sessionId, failed);
            return 0;
        }
        String newWatermark = messages.get(messages.size() - 1).timestamp()
            .atZone(java.time.ZoneId.systemDefault()).toInstant().toString();
        sessions.markDigested(sessionId, newWatermark);
        if (written > 0)
            LOG.info("Session {} consolidated: {} entries（{} prefs/facts/stock + digest）",
                sessionId, written, written - (extraction.conclusions().isBlank() ? 0 : 1));
        return written;
    }

    /** 提炼记录（slug 为 key 组成部分——LLM 给出的语义 slug，白名单校验后使用）。 */
    public record Extracted(String slug, String title, String content) {}

    private record Extraction(String conclusions, List<Extracted> preferences,
                              List<Extracted> facts, List<Extracted> stockFacts) {}

    /**
     * 保守提炼器 — LLM 失败/超时返回 <b>null</b>（不标记 digested，下次触发重试）；
     * 成功但无可提取内容返回空提取（标记 digested，避免重复烧 LLM）。
     * 宁可不沉淀，不可沉淀噪声。
     */
    private Extraction extract(String transcript) {
        try {
            var r = fast.chatStructured(
                "你是对话记忆提炼员。从这段对话中提取**可长期复用的持久信息**，"
                    + "强制保守：寒暄、过程性内容、一次性上下文一律丢弃；拿不准就不提取。"
                    + "preferences=用户偏好（风格/关注点/习惯），facts=值得记住的用户事实"
                    + "（持仓背景/约束条件），conclusions=本轮对话的结论与未决问题（一段话），"
                    + "stockFacts=对话中提到的**具体个股数据**（财务数字/批价/库存/事件，"
                    + "必须带股票代码与数值；只记对话中确实出现的，不推断不补全）。"
                    + "slug 用小写下划线（≤30 字符，stockFacts 以代码开头如 600519_price）。"
                    + "每类最多 2 条，整体最多 5 条。"
                    + "回复 JSON: {\"preferences\":[{\"slug\":\"\",\"title\":\"\",\"content\":\"\"}],"
                    + "\"facts\":[...],\"stockFacts\":[...],\"conclusions\":\"\"}",
                truncate(transcript, 6000));
            return r != null ? parse(r) : null;
        } catch (Exception e) {
            LOG.debug("consolidation extract failed (fail-soft): {}", e.getMessage());
            return null;
        }
    }

    private Extraction parse(JsonObject r) {
        var prefs = new java.util.ArrayList<Extracted>();
        var facts = new java.util.ArrayList<Extracted>();
        var stockFacts = new java.util.ArrayList<Extracted>();
        var stockArr = r.getArray("stockFacts");
        if (stockArr != null) collect(stockArr, stockFacts);
        var arr = r.getArray("preferences");
        if (arr != null) collect(arr, prefs);
        var farr = r.getArray("facts");
        if (farr != null) collect(farr, facts);
        // 放量护栏 ②：每会话总条数上限（prefs 优先，其次 stockFacts，最后 facts）
        var prefTrim = prefs.stream().limit(MAX_EXTRACT).toList();
        var stockTrim = stockFacts.stream()
            .limit(Math.max(0, MAX_EXTRACT - prefTrim.size())).toList();
        var factTrim = facts.stream()
            .limit(Math.max(0, MAX_EXTRACT - prefTrim.size() - stockTrim.size())).toList();
        String conclusions = r.getString("conclusions") != null ? r.getString("conclusions") : "";
        return new Extraction(conclusions, prefTrim, factTrim, stockTrim);
    }

    private void collect(com.jujin.freeway.commons.json.JsonArray arr, List<Extracted> out) {
        for (int i = 0; i < arr.size() && out.size() < MAX_EXTRACT; i++) {
            var o = arr.getObject(i);
            if (o == null) continue;
            String slug = o.getString("slug");
            String content = o.getString("content");
            if (slug == null || content == null || content.isBlank()) continue;
            if (!slug.strip().matches("[a-z0-9_]{3,40}")) continue;   // key 注入防护
            out.add(new Extracted(slug.strip(),
                o.getString("title") != null ? o.getString("title") : slug,
                content.strip()));
        }
    }

    // ── L1：闲置扫荡 ────────────────────────────────────────

    /**
     * 扫荡闲置未提炼会话（调度触发）。数量护栏：单次最多 {@code cap} 个会话。
     *
     * @return 写入记忆总条数
     */
    /** 闲置扫荡（调用方传 420 = 06:00 覆盖前一晚 23:00 起——盘后时段不再顺延 T+34h）。 */
    public int consolidateIdle(long idleMinutes, int cap) {
        int written = 0;
        int handled = 0;
        Instant now = Instant.now();
        for (String sid : sessions.allSessionIds()) {
            try {
                List<ChatMessage> msgs;
                var live = sessions.getMessages(sid);
                if (live == null || live.isEmpty()) continue;
                synchronized (live) {
                    if (live.isEmpty()) continue;
                    msgs = List.copyOf(live);   // 尾元素读取快照（并发 remove(0) 窄窗口，审计 P2-14）
                }
                Instant last = msgs.get(msgs.size() - 1).timestamp()
                    .atZone(java.time.ZoneId.systemDefault()).toInstant();
                if (Duration.between(last, now).toMinutes() < idleMinutes) continue;
                try { written += consolidate(sid); }   // 逐会话隔离（审计 P1：单会话失败不打死扫荡）
                catch (Exception e) { LOG.warn("idle consolidate {} failed: {}", sid, e.getMessage()); }
                if (++handled >= cap) break;
            } catch (Exception e) {
                LOG.warn("idle scan {} failed: {}", sid, e.getMessage());
            }
        }
        if (written > 0) LOG.info("Idle consolidation: {} sessions → {} entries", handled, written);
        return written;
    }

    // ── clearSession 异步提炼（审计 P1：同步 fast model 在 HTTP DELETE 线程可拖数分钟）──

    /**
     * 会话删除前的异步提炼：同步捕获快照（消息 + 归属账户），虚拟线程内提炼写库。
     * 快照后失败仅日志（会话文件已删，sidecar 无意义）——宁丢不阻。
     */
    public void consolidateInBackground(String sessionId) {
        if (sessionId == null) return;
        List<ChatMessage> snapshot;
        String account;
        try {
            var live = sessions.getMessages(sessionId);
            if (live == null || live.size() < MIN_MESSAGES) return;
            synchronized (live) { snapshot = List.copyOf(live); }
            String userId = sessions.userIdOf(sessionId);
            if (userId == null) userId = "local";
            account = accountOf(userId);
        } catch (Exception e) {
            LOG.warn("consolidate snapshot for clear failed: {}", e.getMessage());
            return;
        }
        Thread.ofVirtual().name("consolidate-on-clear").start(() -> {
            try {
                int n = consolidateSnapshot(sessionId, account, snapshot);
                if (n > 0) LOG.info("on-clear consolidation: {} entries", n);
            } catch (Exception e) {
                LOG.warn("on-clear consolidation failed: {}", e.getMessage());
            }
        });
    }

    /** 从快照提炼（水位线不适用——会话已删除；直接全量提炼）。 */
    int consolidateSnapshot(String sessionId, String account, List<ChatMessage> messages)
        throws java.io.IOException, InterruptedException {
        if (messages.size() < MIN_MESSAGES) return 0;
        var transcript = new StringBuilder();
        for (var m : messages) {
            String c = m.content() != null ? m.content() : "";
            transcript.append(m.role()).append(": ").append(c, 0, Math.min(c.length(), 400)).append('\n');
        }
        if (transcript.length() > 6000) transcript.delete(0, transcript.length() - 6000);
        var extraction = extract(transcript.toString());
        if (extraction == null) return 0;
        int written = 0;
        if (!extraction.conclusions().isBlank()
            && memories.write("digest", "sess_digest_" + sessionId,
                "会话结论 " + sessionId.substring(0, Math.min(8, sessionId.length())),
                extraction.conclusions(), 4, null)) written++;
        for (var e : extraction.preferences())
            if (memories.write(account, "user", "user_pref_" + e.slug(), e.title(), e.content(), 7, null)) written++;
        for (var e : extraction.facts())
            if (memories.write(account, "user", "user_fact_" + e.slug(), e.title(), e.content(), 6, null)) written++;
        return written;
    }

    // ── L2：digest 升格 ─────────────────────────────────────

    /**
     * 近 24h 会话 digest → 跨会话模式识别 → 升格 pattern（harness 域）。
     * 单次最多 {@link #MAX_UPGRADE} 条；无新 digest 零 LLM（读列表即短路）。
     */
    public int upgradeDigests() {
        var recent = memories.list("digest", null, 20).stream()   // digest=harness 域，principal 无关
            .filter(d -> d.key().startsWith("sess_digest_"))
            .filter(d -> d.updatedAt() != null
                && d.updatedAt().isAfter(Instant.now().minus(Duration.ofHours(24))))
            .toList();
        if (recent.size() < 2) return 0;   // 单条 digest 无"跨会话"可言

        var sb = new StringBuilder();
        for (var d : recent) sb.append("- ").append(d.content(), 0, Math.min(d.content().length(), 300)).append('\n');
        try {
            var r = fast.chatStructured(
                "你是经验升格员。以下是近一天的会话结论摘要。识别**跨会话重复出现**的规律"
                    + "（同一类判断思路、同一类纠错、同一类用户行为模式）——单会话才出现的不算。"
                    + "每条 ≤60 字。最多 " + MAX_UPGRADE + " 条，没有就空数组。"
                    + "回复 JSON: {\"patterns\":[{\"slug\":\"\",\"title\":\"\",\"content\":\"\"}]}",
                sb.toString());
            if (r == null || r.getArray("patterns") == null) return 0;
            int written = 0;
            var out = new java.util.ArrayList<Extracted>();
            collect(r.getArray("patterns"), out);
            for (var p : out.stream().limit(MAX_UPGRADE).toList()) {
                memories.write("pattern", "upgraded_" + p.slug(), p.title(), p.content(), 6, null);
                written++;
            }
            if (written > 0) LOG.info("L2 upgrade: {} patterns", written);
            return written;
        } catch (Exception e) {
            LOG.debug("upgradeDigests failed (fail-soft): {}", e.getMessage());
            return 0;
        }
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
