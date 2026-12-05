package com.jujin.harness.diagnosis.experience;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.market.Market;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.infra.memory.MemoryStore;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.InvalidationLedger;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.harness.agent.util.Texts;

/**
 * 经验闭环 — agent-autonomy-design §3 的 C1/C2（消费既有账本，自主驱动沉淀）。
 *
 * <p><b>C1 矛盾复盘</b>（{@link #reflectContradictions}）：扫描 DiagnosisMemory 已结算
 * 条目，决策方向与后续行情矛盾（买入但显著亏损/卖出但显著踏空）→ fast model 提炼
 * 跨情景 pattern → MemoryStore（pattern 类型，30d TTL）。既往 resolvePending 只写
 * per-entry reflection；本方法把矛盾提炼成 agent 长期记忆里可复用的规律。
 *
 * <p><b>C2 票据巡检</b>（{@link #checkInvalidations}）：扫描 pending 验证单——
 * 价格型：最新收盘 vs priceLevel 判定应验（invalidated）/ 到期未应验（held）；
 * 语义型：到期后 fast model 判定（失败留待下次）。invalidated → 写 pattern 记忆 +
 * 持仓账户 Webhook 通知。调度触发（SchedulerModule），幂等可重入。
 *
 * <p>判定失败永不抛出（fail-soft）——巡检任务不能被单张坏票杀死。
 */
public final class ExperienceLoop {

    private static final Logger LOG = LoggerFactory.getLogger(ExperienceLoop.class);

    /** 决策-行情矛盾的判定阈值（|rawReturn| 超过此值才算显著）。 */
    public static final double CONTRADICTION_THRESHOLD = 0.03;
    /** 单轮巡检处理的票据上限。 */
    public static final int TICKET_BATCH = 200;

    private final DiagnosisGraph graph;
    private final DiagnosisMemory memory;
    private final MemoryStore memories;
    private final InvalidationLedger tracker;
    private final KLineStore klines;
    private final LlmClient fast;
    private final AccountStore accounts;
    private final EventBus eventBus;

    @Inject
    public ExperienceLoop(DiagnosisGraph graph, DiagnosisMemory memory, MemoryStore memories,
                          InvalidationLedger tracker, KLineStore klines,
                          @Inject("fast") LlmClient fast, AccountStore accounts,
                          EventBus eventBus) {
        this.graph = graph;
        this.memory = memory;
        this.memories = memories;
        this.tracker = tracker;
        this.klines = klines;
        this.fast = fast;
        this.accounts = accounts;
        this.eventBus = eventBus;
    }

    // ── C1：矛盾复盘 → 长期记忆 pattern ─────────────────────

    /**
     * 扫描已结算诊断条目，提炼决策-行情矛盾为 pattern 记忆。
     *
     * @return 本轮写入/刷新的 pattern 条数
     */
    /** 决策-行情背离候选（零 LLM 扫描 ≤5 条——心跳 digest 与 C1 前置共用）。 */
    public java.util.List<String> contradictionCandidates() {
        var out = new java.util.ArrayList<String>();
        for (var entry : memory.listEntries()) {
            if (entry.pending() || entry.reflection() == null || entry.reflection().isBlank()) continue;
            double raw = parseReturn(entry.rawReturn());
            if (!contradicts(entry.decision(), raw)) continue;
            out.add(entry.ticker() + " " + entry.decision() + " 但实际 " + entry.rawReturn()
                + "（" + Texts.truncate(entry.reflection(), 100) + "）");
            if (out.size() >= 5) break;
        }
        return out;
    }

    public int reflectContradictions() {
        int written = 0;
        for (var entry : memory.listEntries()) {
            try {
                if (entry.pending() || entry.reflection() == null || entry.reflection().isBlank())
                    continue;
                double raw = parseReturn(entry.rawReturn());
                if (!contradicts(entry.decision(), raw)) continue;
                // key 固定 per ticker+style：重复矛盾 = 刷新内容与 TTL（不堆积）
                String key = "diag-contradiction-" + entry.ticker()
                    + "-" + (entry.investStyle() != null ? entry.investStyle() : "default");
                // 新鲜度门：当日已提炼过就跳过（防同一矛盾每天重复烧 fast model，审计 P2-6）
                // 存在即当日已提炼（key 固定 per ticker+style，当日刷新 updatedAt=今天）：
                // 用 exists 不强化 hits（新鲜度门的读取不是召回，审计 P2-9）
                if (memories.exists(key)) {
                    continue;
                }
                String content = patternText(entry, raw);
                if (content == null) continue;
                memories.write("pattern", key,
                    "决策复盘: " + entry.ticker() + " " + entry.decision(),
                    content, 3, entry.investStyle());
                written++;
            } catch (Exception e) {
                LOG.warn("reflectContradictions skip {}: {}", entry.ticker(), e.getMessage());
            }
        }
        if (written > 0) LOG.info("ExperienceLoop C1: {} contradiction patterns written", written);
        return written;
    }

    /** 决策方向与行情矛盾：买入但显著亏损 / 卖出但显著踏空。 */
    static boolean contradicts(String decision, double rawReturn) {
        if (decision == null) return false;
        String d = decision.toUpperCase();
        boolean bullish = d.equals("BUY") || d.equals("OVERWEIGHT");
        boolean bearish = d.equals("SELL") || d.equals("UNDERWEIGHT");
        return (bullish && rawReturn <= -CONTRADICTION_THRESHOLD)
            || (bearish && rawReturn >= CONTRADICTION_THRESHOLD);
    }

    static double parseReturn(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        String s = raw.trim();
        boolean percent = s.endsWith("%") || s.endsWith("％");
        try {
            double v = Double.parseDouble(s.replace("%", "").replace("％", "").trim());
            // PastEntry 存的是 "-0.5%"；阈值按小数比较，必须 /100，不能把 -0.5 当 -50%。
            return percent ? v / 100.0 : v;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** fast model 把单次矛盾提炼成可复用规律；失败降级为模板文本（不丢经验）。 */
    private String patternText(DiagnosisMemory.PastEntry entry, double raw) {
        String fallback = "在" + (entry.investStyle() != null ? entry.investStyle() : "default")
            + "风格下，" + entry.date() + " 对 " + entry.ticker() + " 给出 " + entry.decision()
            + "（置信 " + entry.confidence() + "），最终收益 " + String.format("%+.1f%%", raw * 100)
            + " —— 与决策方向矛盾。原反思：" + entry.reflection();
        try {
            var r = fast.chatStructured(
                com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh("投资复盘提炼员") + "把一次失败的诊断决策提炼成一条可复用的经验规律（不引用具体日期，"
                    + "聚焦「什么样的情境+什么信号组合容易误判+下次先验证什么」。50 字以内。"
                    + "回复 JSON: {\"pattern\": \"...\"}",
                "决策: " + entry.decision() + "（置信 " + entry.confidence() + "）\n"
                    + "结果: 收益 " + String.format("%+.1f%%", raw * 100) + "\n"
                    + "原诊断理由: " + Texts.truncate(entry.reasoning(), 400) + "\n"
                    + "原反思: " + Texts.truncate(entry.reflection(), 400));
            String p = r != null ? r.getString("pattern") : null;
            return p != null && !p.isBlank() ? p : fallback;
        } catch (Exception e) {
            return fallback;
        }
    }

    /**
     * 单只股票立即复盘（工具面入口 reflect_diagnosis）— 复用手动端点同款路径：
     * 取 pending 条目 → resolvePending（行情对照 + LLM 反思）→ 返回摘要。
     */
    public String reflectNow(String code) {
        try {
            String norm = code == null ? "" : code.trim();
            var pending = memory.getPending(norm).orElse(null);
            if (pending == null) return norm + " 无待复盘的诊断记忆";
            Market market = pending.market() != null ? Market.parse(pending.market()) : Market.CN;
            graph.resolvePending(norm, market, pending, pending.investStyle());
            var resolved = memory.getPending(norm).orElse(null);
            if (resolved != null && !resolved.pending())
                return norm + " 复盘完成: 收益 " + resolved.rawReturn() + "，反思: "
                    + Texts.truncate(resolved.reflection(), 300);
            return norm + " 复盘未完成（行情数据可能不足，下次再试）";
        } catch (Exception e) {
            return "复盘失败: " + e.getMessage();   // fail-soft（resolvePending 可抛坏日期等）
        }
    }

    // ── C2：验证单巡检 ──────────────────────────────────────

    /**
     * 巡检 pending 验证单：价格条件应验/到期结算 + 记忆沉淀 + 持仓通知。
     *
     * @return 本轮结算（invalidated/held）的票据数
     */
    public int checkInvalidations() {
        int settled = 0;
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        for (var t : tracker.pending(TICKET_BATCH)) {
            try {
                if ("price".equals(t.conditionType()) && t.priceLevel() != null) {
                    BigDecimal hitClose = invalidatedClose(t);
                    if (hitClose != null) {
                        settleAndMemorialize(t, "invalidated",
                            "价格条件应验: close=" + hitClose + " vs level=" + t.priceLevel());
                        settled++;
                    } else if (isDue(t, today)) {
                        if (tracker.settle(t.id(), "held",
                            "观察期到期（" + t.dueDate() + "），价格条件未应验")) settled++;
                    }
                } else if (isDue(t, today)) {
                    // 语义型 → fast model 判定（不可判定则留待下次）
                    var verdict = semanticJudge(t);
                    if (verdict == null) continue;
                    if (tracker.settle(t.id(), verdict.verdict(), verdict.note())) {
                        if ("invalidated".equals(verdict.verdict())) {
                            memorializeInvalidation(t, verdict.note());
                            notifyHoldings(t);
                        }
                        settled++;
                    }
                }
            } catch (Exception e) {
                LOG.warn("checkInvalidations skip ticket #{}: {}", t.id(), e.getMessage());
            }
        }
        if (settled > 0) LOG.info("ExperienceLoop C2: {} tickets settled", settled);
        return settled;
    }

    /** 价格条件语义（DiagnosisClosureService 同源）："跌破 X" → below，close ≤ level 应验。 */
    static boolean priceConditionMet(InvalidationLedger.Ticket t, BigDecimal close) {
        boolean below = t.direction() == null || "below".equalsIgnoreCase(t.direction());
        int cmp = close.compareTo(t.priceLevel());
        return below ? cmp <= 0 : cmp >= 0;
    }

    static boolean isDue(InvalidationLedger.Ticket t, LocalDate today) {
        if (t.dueDate() == null || t.dueDate().isBlank()) return false;
        try { return !LocalDate.parse(t.dueDate()).isAfter(today); }
        catch (Exception e) { return false; }
    }

    /**
     * 建单以来是否任一日收盘触发阈值（RAW 口径）。
     * 只看最新一根会让“中途跌破后反弹”漏判，最后还以 held 记成判断正确。
     */
    private BigDecimal invalidatedClose(InvalidationLedger.Ticket t) {
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        LocalDate from = today.minusDays(14);
        if (t.createdAt() != null && t.createdAt().length() >= 10) {
            try { from = LocalDate.parse(t.createdAt().substring(0, 10)); }
            catch (Exception ignored) { }
        }
        var bars = klines.query(t.code(), from, today, KLineStore.ADJUST_NONE);
        if (bars.isEmpty()) return null;
        for (var b : bars) {
            if (!b.date().isBefore(from) && b.close() != null
                    && priceConditionMet(t, b.close())) {
                return b.close();
            }
        }
        return null;
    }

    /** 语义型失效条件判定 — fail-soft（返回 null = 本轮不结算）。 */
    private record Verdict(String verdict, String note) {}

    private Verdict semanticJudge(InvalidationLedger.Ticket t) {
        try {
            var r = fast.chatStructured(
                com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh("失效条件核验员") + "给定的诊断失效条件（语义描述）与该股近期行情/基本面摘要，"
                    + "判定失效条件是否应验。应验=invalidated，未应验=held，证据不足=null。"
                    + "回复 JSON: {\"verdict\":\"invalidated|held|null\",\"note\":\"判定依据，中文一句\"}",
                "失效条件: " + t.invalidation() + "\n"
                    + "原决策: " + t.decision() + "（" + t.createdAt() + "）\n"
                    + "近期行情: " + recentBarsSummary(t.code()));
            String v = r != null ? r.getString("verdict") : null;
            if (v == null || "null".equals(v)) return null;
            if (!"invalidated".equals(v) && !"held".equals(v)) return null;
            String note = r.getString("note") != null ? r.getString("note") : "语义判定";
            return new Verdict(v, note);
        } catch (Exception e) {
            LOG.debug("semanticJudge failed for #{}: {}", t.id(), e.getMessage());
            return null;
        }
    }

    private String recentBarsSummary(String code) {
        var bars = klines.query(code, com.jujin.harness.market.TimeUtils.nowCn().minusDays(30), com.jujin.harness.market.TimeUtils.nowCn(),
            KLineStore.ADJUST_NONE);
        if (bars.isEmpty()) return "（无本地行情）";
        var last = bars.get(bars.size() - 1);
        return bars.size() + " 根日线，最新 " + last.date() + " 收盘 " + last.close();
    }

    // ── 结算副作用 ──────────────────────────────────────────

    /** 价格型应验：结算 + 记忆 + 通知（一条龙，settle 失败则不做副作用）。 */
    private void settleAndMemorialize(InvalidationLedger.Ticket t, String verdict, String note) {
        if (!tracker.settle(t.id(), verdict, note)) return;
        if ("invalidated".equals(verdict)) {
            memorializeInvalidation(t, note);
            notifyHoldings(t);
        }
    }

    private void memorializeInvalidation(InvalidationLedger.Ticket t, String note) {
        try {
            memories.write("pattern",
                "diag-invalidated-" + t.code() + "-" + t.investStyle(),
                "失效应验: " + t.code() + " " + t.decision(),
                "诊断决策 " + t.decision() + "（" + t.createdAt() + "，置信 " + t.confidence()
                    + "）的失效条件应验：" + t.invalidation() + "。判定依据：" + note,
                4, t.investStyle());
        } catch (Exception e) {
            LOG.debug("memorialize failed: {}", e.getMessage());
        }
    }

    /** 持仓账户通知 — 持有该股的每个账户发布一条事件（S3-1：webhook 发送归 app 层映射）。 */
    private void notifyHoldings(InvalidationLedger.Ticket t) {
        if (eventBus == null) return;
        try {
            for (var a : accounts.accounts()) {
                boolean holding = accounts.holdings(a.id()).stream()
                    .anyMatch(l -> t.code().equals(l.code()));
                if (holding) {
                    eventBus.publishEvent(new NotificationEvent.InvalidationTriggered(
                        t.code(), t.name(), a.id(),
                        "失效条件应验：" + t.invalidation() + " —— 账户 " + a.id()
                            + " 当前持有，请复核（原决策 " + t.decision() + "）"));
                }
            }
        } catch (Exception e) {
            LOG.debug("notifyHoldings failed: {}", e.getMessage());
        }
    }

}
