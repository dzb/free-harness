package com.jujin.harness.diagnosis.experience;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.runner.LlmTurnChat;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.InvalidationLedger;
import com.jujin.harness.market.store.KLineStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.harness.agent.util.Texts;

/**
 * 心跳 — 自主性的时间结构（agent-autonomy-design §7）。
 *
 * <p>每次 tick = 一次受限的 {@link AgentRunner} 自主决策（心跳专用 spec + maxTurns=6
 * 预算）。分层职责：
 * <ol>
 *   <li><b>节拍判定</b>（{@link HeartbeatClock}，纯函数）——调度器只当闹钟，本类持有节拍表</li>
 *   <li><b>确定性先手</b>——票据结算委托 {@link ExperienceLoop#checkInvalidations()}
 *       （价格型零 LLM 幂等；语义型到期走 fast model 判定）；它本身就是心跳的第一行动</li>
 *   <li><b>StateDigest 确定性拼装</b>（零 LLM）——待办票据 / 数据新鲜度缺口 /
 *       上轮未竟子目标 / 市场脉搏；<b>空 digest 且无结算 → no-op 不调 LLM</b>（成本大头）</li>
 *   <li><b>自主决策</b>——digest 非空才喂 AgentRunner：结算票据（settle_invalidation）/
 *       补采（request_collection）/ 沉淀记忆（memory_write），一次心跳一个主行动；
 *       scratchpad → 状态文件 → 下轮 digest.pendingSubgoals（跨心跳续跑）</li>
 * </ol>
 *
 * <p>安全栏：心跳专用 spec 按<b>纳入式白名单</b>选能力组（quotes/market-data/data-router/
 * invalidation/memory/diagnosis-history）——orchestration/backtest/portfolio/mcp/web
 * 不在视野里，agent 无从调用；产出落 memory 不落诊断账本（PM 编排先例）。
 * 状态文件 {@code runtimeDir()/heartbeat.json}（易失域，AtomicWrite 原子写）。
 */
public final class AgentHeartbeat {

    private static final Logger LOG = LoggerFactory.getLogger(AgentHeartbeat.class);

    /** 心跳专用选择 — 纳入式白名单（看不到的能力调不到）。 */
    static final AgentSpec HEARTBEAT_SPEC = new AgentSpec("agent-heartbeat", "心跳巡检",
        List.of("quotes", "market-data", "data-router", "invalidation", "memory", "diagnosis-history"),
        java.util.Set.of("reflect_diagnosis"),   // 结构化护栏：正式复盘账本不归心跳（§7.3 FORBIDDEN 档）
        "执行一轮心跳巡检：依据待办摘要采取一个最有价值的行动"
            + "（结算应验票据 / 触发缺口数据补采 / 沉淀一条经验记忆），或判定无事可做。",
        "采取的行动有可验证回执（结算回执/采集回执/记忆写入回执）；"
            + "判定无事可做时明确说明理由。单次心跳只做一个主行动。");

    private static final ZoneId ZONE = ZoneId.systemDefault();

    private final AbilityRegistry abilities;
    private final ToolRuntime toolRuntime;
    private final LlmClient fast;
    private final InvalidationLedger tracker;
    private final com.jujin.harness.market.service.DataAvailabilityRouter dataRouter;
    private final KLineStore klines;
    private final AccountStore accounts;
    private final ExperienceLoop experience;
    private final EventBus eventBus;
    private final HeartbeatClock clock;
    /** 最近 N 次心跳报告（内存 deque——AgentView 可观测补全，对标 cindy heartbeat 精化）。
     *  轮次 4 修复 #1：写方心跳虚拟线程 / 读方 HTTP status 线程——同步访问 + 上限淘汰
     *  （此前裸 ArrayDeque 无界 push，CME 与慢泄漏双风险）。 */
    private static final int RECENT_REPORTS_MAX = 12;
    private final java.util.ArrayDeque<String> recentReports = new java.util.ArrayDeque<>();
    private final Object recentReportsLock = new Object();
    private final int intervalMinutes;
    private final Path stateFile;
    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    @Inject
    public AgentHeartbeat(AbilityRegistry abilities, ToolRuntime toolRuntime,
                          @Inject("fast") LlmClient fast, InvalidationLedger tracker,
                          com.jujin.harness.market.service.DataAvailabilityRouter dataRouter,
                          KLineStore klines, AccountStore accounts, ExperienceLoop experience,
                          EventBus eventBus,
                          @com.jujin.freeway.ioc.annotation.Symbol("${HEARTBEAT_INTERVAL_MINUTES:30}")
                          int intervalMinutes) {
        this.abilities = abilities;
        this.toolRuntime = toolRuntime;
        this.fast = fast;
        this.tracker = tracker;
        this.dataRouter = dataRouter;
        this.klines = klines;
        this.accounts = accounts;
        this.experience = experience;
        this.eventBus = eventBus;
        this.clock = new HeartbeatClock(intervalMinutes);
        this.intervalMinutes = intervalMinutes;
        this.stateFile = DataLayout.runtimeDir().resolve("heartbeat.json");
    }

    // ── 状态（易失域，原子写）────────────────────────────────

    private record State(String lastPreMarket, String lastIntraday, String lastPostMarket,
                         String lastIdle, String scratchpad, String lastReport) {
        static final State EMPTY = new State(null, null, null, null, "", "");

        ZonedDateTime at(String s) {
            try { return s != null ? Instant.parse(s).atZone(ZONE) : null; }
            catch (Exception e) { return null; }
        }
    }

    private State load() {
        if (!Files.isRegularFile(stateFile)) return State.EMPTY;
        try {
            var o = JsonUtils.parseObject(Files.readString(stateFile));
            if (o == null) return State.EMPTY;
            return new State(o.getString("lastPreMarket"), o.getString("lastIntraday"),
                o.getString("lastPostMarket"), o.getString("lastIdle"),
                o.getString("scratchpad") != null ? o.getString("scratchpad") : "",
                o.getString("lastReport"));
        } catch (Exception e) {
            LOG.warn("heartbeat state read failed (reset): {}", e.getMessage());
            return State.EMPTY;
        }
    }

    private void save(State s, HeartbeatReport report) {
        try {
            var o = JsonUtils.parseObject("{}");
            o.put("lastPreMarket", s.lastPreMarket);
            o.put("lastIntraday", s.lastIntraday);
            o.put("lastPostMarket", s.lastPostMarket);
            o.put("lastIdle", s.lastIdle);
            o.put("scratchpad", s.scratchpad);
            o.put("lastReport", report != null ? report.toJson() : s.lastReport);
            AtomicWrite.write(stateFile, o.toString());
        } catch (Exception e) {
            LOG.warn("heartbeat state write failed: {}", e.getMessage());
        }
    }

    /** 观测面（GET /api/heartbeat/status）—— 状态文件快照 + in-flight 标记。 */
    public Map<String, Object> status() {
        State s = load();
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("lastPreMarket", s.lastPreMarket());
        m.put("lastIntraday", s.lastIntraday());
        m.put("lastPostMarket", s.lastPostMarket());
        m.put("lastIdle", s.lastIdle());
        m.put("inFlight", inFlight.get());
        m.put("scratchpad", s.scratchpad() != null && !s.scratchpad().isBlank()
            ? Texts.truncate(s.scratchpad(), 300) : null);
        m.put("lastReport", s.lastReport());
        m.put("nextWindows", "交易日 08:30-09:30 盘前 / 09:30-15:00 盘中（每 "
            + intervalMinutes + " 分钟）/ 15:30-16:30 盘后；非交易日 09:00-17:00");
                synchronized (recentReportsLock) {
            m.put("recentReports", java.util.List.copyOf(recentReports));
        }
        // 矛盾候选（ExperienceLoop C1 同源零 LLM 扫描——P1-8 可观测补全）
        try { m.put("contradictionCandidates", experience.contradictionCandidates()); }
        catch (Exception ignored) { }
        return m;
    }

    // ── 节拍入口 ────────────────────────────────────────────

    /**
     * 调度器 5 分钟 tick — 只做时钟判定（快），触发后放虚拟线程异步执行
     * （确定性扫描 + LLM 决策在虚拟线程，不阻塞调度线程）。
     *
     * @return 本 tick 的处置说明（no-fire / 已触发 / in-flight 跳过）
     */
    public String tick() {
        return tick(false);
    }

    /** 手动触发（trigger 路由）——绕过节拍窗口，仍走互斥与完整流程。 */
    public String tick(boolean force) {
        State st = load();
        ZonedDateTime now = ZonedDateTime.now(ZONE);
        // 手动触发也按当前时间判真实相位（原实现恒 INTRADAY，盘后/非交易日触发时报告相位失真）
        var decision = force
            ? new HeartbeatClock.Decision(
                java.util.Objects.requireNonNullElse(HeartbeatClock.phaseOf(now),
                    HeartbeatClock.Phase.IDLE_DAY),
                true, "手动触发（相位按当前时间判定）")
            : clock.decide(now, st.at(st.lastPreMarket()), st.at(st.lastIntraday()),
                st.at(st.lastPostMarket()), st.at(st.lastIdle()));
        if (!decision.fire()) {
            LOG.debug("heartbeat: no fire — {}", decision.reason());
            return "no-fire: " + decision.reason();
        }
        if (!inFlight.compareAndSet(false, true)) {
            return "skipped: 上一次心跳仍在执行";
        }
        Thread.ofVirtual().name("heartbeat-" + decision.phase()).start(() -> {
            try {
                runPhase(decision.phase(), st, now, force);
            } catch (Throwable t) {
                LOG.error("heartbeat phase {} failed: {}", decision.phase(), t.getMessage(), t);
            } finally {
                inFlight.set(false);
            }
        });
        return "fired: " + decision.phase() + "（" + decision.reason() + "）";
    }

    // ── 单次心跳本体（虚拟线程）──────────────────────────────

    private void runPhase(HeartbeatClock.Phase phase, State st, ZonedDateTime now, boolean force) {
        long t0 = System.currentTimeMillis();
        // force = 手动触发：不 markFired——去抖状态只归节拍路径所有
        // 1) 确定性先手：价格型票据结算（零 LLM，幂等——盘中每跳都会复核）
        int settled = 0;
        try { settled = experience.checkInvalidations(); }
        catch (Exception e) { LOG.warn("heartbeat deterministic sweep failed: {}", e.getMessage()); }

        // 2) StateDigest 确定性拼装（零 LLM）
        String digest = buildDigest(st);

        // 3) 空转短路 — 无待办（有结算但 digest 空也归 no-op：先手已完成本轮工作）
        if (digest.isBlank()) {
            if (!force) st = markFired(st, phase, now);
            save(st, new HeartbeatReport(phase, "no-op",
                settled > 0 ? "先手已结算 " + settled + " 张价格票据，无其他待办" 
                    : "无待办（无结算/无缺口/无未竟子目标）",
                true, 0, System.currentTimeMillis() - t0));
            LOG.info("heartbeat {}: no-op（settled={}，零自主决策 LLM）", phase, settled);
            return;
        }

        // 4) 自主决策 — 一次心跳一个主行动
        HeartbeatReport report;
        try {
            toolRuntime.resetRun();
            // 复核关（故意的）：maxTurns=6 的单行动心跳不值得复核开销（与 ChatAgent 同理）
            var runner = com.jujin.harness.diagnosis.runner.AgentRunnerFactory.runnerNoReview(fast, toolRuntime, abilities,
                AgentRunner.RunBudget.of(6));
            var r = runner.run(HEARTBEAT_SPEC, Ability.Bindings.of(Map.of("market", Market.CN.name())),
                digest, new AgentRunner.Options(heartbeatPreamble(phase), null, false,
                    null, null, "heartbeat"));
            String action = r.reason() == AgentRunner.StopReason.ANSWERED ? "acted"
                : r.reason() == AgentRunner.StopReason.WRAPUP_TIMEOUT ? "timeout"
                : r.reason().name().toLowerCase();
            String summary = r.answer() != null ? Texts.truncate(r.answer(), 600)
                : r.reason() == AgentRunner.StopReason.WRAPUP_TIMEOUT ? "收尾超时，未给出结论"
                : "runner 异常终止（" + r.reason() + "）";
            report = new HeartbeatReport(phase, action, summary,
                r.answer() == null, r.turns(), System.currentTimeMillis() - t0);
            if (!force) st = markFired(st, phase, now);
            st = new State(st.lastPreMarket(), st.lastIntraday(), st.lastPostMarket(), st.lastIdle(),
                r.scratchpad() != null ? r.scratchpad() : st.scratchpad(), st.lastReport());
            synchronized (recentReportsLock) {
                recentReports.push(com.jujin.harness.market.TimeUtils.nowCn() + " " + action
                    + " " + (r.answer() != null ? r.answer().substring(0, Math.min(120, r.answer().length())) : ""));
                while (recentReports.size() > RECENT_REPORTS_MAX) recentReports.pollLast();
            }
        } catch (Exception e) {
            LOG.error("heartbeat runner failed: {}", e.getMessage(), e);
            report = new HeartbeatReport(phase, "error", Texts.truncate(e.getMessage(), 200), true,
                0, System.currentTimeMillis() - t0);   // error = 未执行任何行动，noop 语义成立（审计 P2-17）
            if (!force) st = markFired(st, phase, now);
        }
        save(st, report);
        LOG.info("heartbeat {}: {}（{} ms）", phase, report.action(), report.elapsedMs());

        // 5) 盘后摘要推送（H3）——有实质内容才发（Webhook 未配置时内部静默）
        if (phase == HeartbeatClock.Phase.POST_MARKET && eventBus != null
            && report.summary() != null && !"no-op".equals(report.action())) {
            try { eventBus.publishEvent(new NotificationEvent.HeartbeatSummary(
                "心跳盘后摘要 [" + com.jujin.harness.market.TimeUtils.nowCn() + "]：" + report.summary())); }
            catch (Exception e) { LOG.debug("heartbeat push failed: {}", e.getMessage()); }
        }
    }

    private record HeartbeatReport(HeartbeatClock.Phase phase, String action, String summary,
                                   boolean noop, int turns, long elapsedMs) {
        Map<String, Object> toJson() {
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("phase", phase.name());
            m.put("action", action);
            m.put("summary", summary);
            m.put("noop", noop);
            m.put("turns", turns);
            m.put("elapsedMs", elapsedMs);
            m.put("at", Instant.now().toString());
            return m;
        }
    }

    private State markFired(State s, HeartbeatClock.Phase phase, ZonedDateTime now) {
        String ts = now.toInstant().toString();
        return switch (phase) {
            case PRE_MARKET -> new State(ts, s.lastIntraday(), s.lastPostMarket(), s.lastIdle(),
                s.scratchpad(), s.lastReport());
            case INTRADAY -> new State(s.lastPreMarket(), ts, s.lastPostMarket(), s.lastIdle(),
                s.scratchpad(), s.lastReport());
            case POST_MARKET -> new State(s.lastPreMarket(), s.lastIntraday(), ts, s.lastIdle(),
                s.scratchpad(), s.lastReport());
            case IDLE_DAY -> new State(s.lastPreMarket(), s.lastIntraday(), s.lastPostMarket(), ts,
                s.scratchpad(), s.lastReport());
        };
    }

    // ── StateDigest 确定性拼装（零 LLM）──────────────────────

    /**
     * 非空返回待办文本；空白 = 无待办（no-op 短路）。
     * 块：未决到期票据（语义型——价格型已由确定性先手结算）/ 新鲜度缺口 / 上轮未竟子目标 / 市场脉搏。
     */
    private String buildDigest(State st) {
        var sb = new StringBuilder();
        // 待办票据（到期未决 = 确定性先手没结掉的语义型）
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        var due = tracker.pending(20).stream()
            .filter(t -> ExperienceLoop.isDue(t, today))
            .filter(t -> !"price".equals(t.conditionType()))   // 价格型先手已结；无行情价格票不诱导盲结
            .limit(5).toList();
        if (!due.isEmpty()) {
            sb.append("## 到期未决验证单\n");
            for (var t : due)
                sb.append("- #").append(t.id()).append(' ').append(t.code()).append(' ')
                  .append(t.name() != null ? t.name() : "").append("（").append(t.decision())
                  .append("）失效条件: ").append(Texts.truncate(t.invalidation(), 120))
                  .append("，到期 ").append(t.dueDate()).append("——可用 settle_invalidation 结算。\n");
        }
        // 数据新鲜度缺口（自选股最新日线落后于最近交易日）
        var gaps = freshnessGaps();
        if (!gaps.isEmpty()) {
            sb.append("## 数据新鲜度缺口\n");
            for (String g : gaps) sb.append("- ").append(g).append("——可用 ensure_data 补采。\n");
        }
        // 上轮未竟子目标（scratchpad 跨心跳续跑）
        if (st.scratchpad() != null && !st.scratchpad().isBlank()) {
            sb.append("## 上轮未竟工作笔记（若有剩余价值请续做或收尾，否则更新）\n")
              .append(Texts.truncate(st.scratchpad(), 500)).append('\n');
        }
        // 矛盾候选（ExperienceLoop C1 同源零 LLM 扫描——StateDigest 第四原料）
        try {
            var cc = experience.contradictionCandidates();
            if (!cc.isEmpty()) {
                sb.append("## 矛盾候选（结论与行情背离——请审视或结算）\n");
                for (var c : cc) sb.append("- ").append(c).append('\n');
            }
        } catch (Exception ignored) { }
        // 市场脉搏
        String pulse = marketPulse();
        if (pulse != null) sb.append("## 市场脉搏\n- ").append(pulse).append('\n');
        return sb.toString().strip();
    }

    /** 自选股日线新鲜度缺口（≤5 条）——归口 DataAvailabilityRouter 决策（单一真源，data-router-design §1.3）。 */
    private List<String> freshnessGaps() {
        var out = new ArrayList<String>();
        try {
            for (String code : accounts.watchlist(AccountStore.DEFAULT_ID)) {
                var d = dataRouter.decide(code, com.jujin.harness.market.service.DataAvailabilityRouter.Topic.KLINE);
                if (d.status() != com.jujin.harness.market.service.DataAvailabilityRouter.Status.LOCAL_HIT) {
                    out.add(code + " K线 " + d.status()
                        + d.freshest().map(f -> "（最新 " + f + "）").orElse(""));
                    if (out.size() >= 5) break;
                }
            }
        } catch (Exception e) {
            LOG.debug("freshnessGaps failed: {}", e.getMessage());
        }
        return out;
    }

    private String marketPulse() {
        try {
            var bars = klines.query(com.jujin.harness.market.IndexCode.SHCOMP, com.jujin.harness.market.TimeUtils.nowCn().minusDays(7), com.jujin.harness.market.TimeUtils.nowCn(),
                KLineStore.ADJUST_NONE);
            if (bars.size() < 2) return null;
            var last = bars.get(bars.size() - 1);
            var prev = bars.get(bars.size() - 2);
            double pct = prev.close().signum() == 0 ? 0 : last.close().subtract(prev.close())
                .doubleValue() / prev.close().doubleValue() * 100;
            return "上证指数 " + last.date() + " 收盘 " + last.close()
                + String.format("（%+.2f%%）", pct);
        } catch (Exception e) {
            return null;
        }
    }

    private String heartbeatPreamble(HeartbeatClock.Phase phase) {
        return com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh(
            "free-harness 的心跳巡检 agent（相位：" + phase + "）")
            + "你只做一个主行动：从待办里挑最有价值的一项执行，或判定无事可做。"
            + "不要展开研究，不要连续调用多个工具。结论用中文一句话。";
    }

}
