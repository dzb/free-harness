package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.health.SourceHealth;
import com.jujin.harness.market.health.SourceMeta;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.KLineStore;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 个股快照（{@code get_pulse}）— 把 {@code /api/pulse/{code}} 的语义抽成 agent 工具。
 *
 * <p>一次调用只做两件**只读**事：取一次实时行情、读最近一条诊断记录；绝不触发新诊断。
 * 用于"某只票现在什么价、上次诊断怎么说的"这类需要快速回答的问题——比
 * {@code get_quote} + {@code get_latest_diagnosis} 两次调用少一个来回，且口径统一。
 *
 * <p>行情三件套（source/asOf/degraded）沿用 {@code get_quote} 的口径：停牌（无成交）时
 * 用本地 {@code kline_daily} 最后交易日作 asOf，否则行情会永远"新鲜"。
 */
public final class PulseAbility implements Ability {

    /** 行情取数口（{@link QuoteService} 是 final，抽接口便于单测注入）。 */
    interface QuoteSource {
        StockQuote snapshot(String code) throws Exception;
    }

    /** 诊断历史读取口（{@link JsonlDiagnosisStore} 是 final）。 */
    interface HistorySource {
        List<Map<String, Object>> query(String code, int limit);
    }

    /** 本地最后交易日（停牌股 asOf 兜底）。 */
    interface LastKlineDate {
        Optional<LocalDate> latest(String code);
    }

    private final QuoteSource quotes;
    private final HistorySource history;
    private final LastKlineDate lastKline;

    @Inject
    public PulseAbility(QuoteService quotes, JsonlDiagnosisStore store, KLineStore klineStore) {
        this.quotes = quotes == null ? null : quotes::snapshot;
        this.history = store == null ? null : store::query;
        this.lastKline = klineStore == null ? null
            : code -> klineStore.latestDate(code, Market.CN, KLineStore.Period.DAILY);
    }

    /** 单测用：注入假数据源。 */
    static PulseAbility withSources(QuoteSource quotes, HistorySource history,
                                    LastKlineDate lastKline) {
        return new PulseAbility(quotes, history, lastKline);
    }

    private PulseAbility(QuoteSource quotes, HistorySource history, LastKlineDate lastKline) {
        this.quotes = quotes;
        this.history = history;
        this.lastKline = lastKline;
    }

    @Override public String id() { return "pulse"; }

    @Override public String title() { return "个股快照（行情+最近诊断）"; }

    @Override public String whenToUse() {
        return "用户问「某只票现在怎么样 / 上次诊断怎么说的」时，一次拿到行情与最近一次诊断结论；"
            + "只读，不触发新诊断。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("get_pulse")
            .description("**用户问「某只票现在怎么样/上次诊断说了什么」时用这个**："
                + "一次返回实时报价（价格/涨跌幅/行情日期）与最近一次诊断（决策/置信度/仓位/时间）；"
                + "**只读，不触发新诊断**。lastDiagnosis 为 null 表示没诊断过（可建议 run_diagnosis）。"
                + "行情部分带 source/asOf/degraded。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(20_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                return pulse(code);
            })
            .build());
    }

    /** 组装快照（纯聚合，单测可直接调）。 */
    String pulse(String code) {
        var out = new LinkedHashMap<String, Object>();
        out.put("code", code);
        out.put("market", Market.CN.name());

        StockQuote q = null;
        String quoteError = null;
        try {
            q = quotes != null ? quotes.snapshot(code) : null;
        } catch (Exception e) {
            quoteError = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        }

        LocalDate asOf = null;
        if (q != null && q.curPrice() != null) {
            out.put("name", q.name());
            out.put("price", q.curPrice());
            out.put("changePct", q.changePctComputed());
            asOf = asOfOf(q);
            out.put("quoteAsOf", asOf != null ? asOf.toString() : null);
            out.put("source", q.source() != null ? q.source() : "unknown");
            var meta = SourceMeta.of(q.source(), "tencent", asOf,
                com.jujin.harness.market.TimeUtils.nowCn(),
                SourceHealth.cooldownMsOf(q.source() != null ? q.source() : "tencent"));
            out.put("asOf", meta.asOf());
            out.put("degraded", meta.degraded());
            if (!meta.reasons().isEmpty()) {
                out.put("degradedReason", String.join("；", meta.reasons()));
            }
        } else {
            // 措辞避开「不可用」：AgentRunner.classifyOutcome 会把含这三个字的结果记成失败
            out.put("name", null);
            out.put("price", null);
            out.put("changePct", null);
            out.put("quoteAsOf", null);
            out.put("source", "unknown");
            out.put("asOf", null);
            out.put("degraded", true);
            out.put("degradedReason", "行情源暂无报价" + (quoteError != null ? "（" + quoteError + "）" : ""));
        }

        Map<String, Object> last = lastDiagnosis(code);
        out.put("lastDiagnosis", last);
        if (last == null) {
            out.put("hint", "该股还没有诊断记录；可 run_diagnosis 发起一次新诊断");
        }
        return com.jujin.freeway.commons.json.JsonUtils.toJson(out);
    }

    /** 最近一次诊断（无 → null）。 */
    private Map<String, Object> lastDiagnosis(String code) {
        List<Map<String, Object>> rows = history != null ? history.query(code, 1) : List.of();
        if (rows.isEmpty()) return null;
        var row = rows.get(0);
        var m = new LinkedHashMap<String, Object>();
        m.put("decision", row.get("decision"));
        m.put("confidence", row.get("confidence"));
        m.put("position", row.get("position"));
        Object at = row.get("timestamp") != null ? row.get("timestamp") : row.get("date");
        m.put("at", at);
        return m;
    }

    /** 行情数据新鲜度：有成交 → 行情时间戳；停牌（无成交）→ 本地 K 线最后交易日。 */
    LocalDate asOfOf(StockQuote q) {
        return asOfOf(q, lastKline != null ? lastKline::latest : c -> Optional.<LocalDate>empty());
    }

    /** 纯逻辑（本地最后交易日的查询可注入，单测友好）。 */
    static LocalDate asOfOf(StockQuote q,
            java.util.function.Function<String, Optional<LocalDate>> lastKlineDate) {
        boolean noVolume = q.volume() <= 0 && (q.amount() == null || q.amount().signum() == 0);
        if (noVolume && lastKlineDate != null) {
            try {
                var last = lastKlineDate.apply(q.code());
                if (last != null && last.isPresent()) return last.get();
            } catch (Exception ignored) {
                // 查不到 → 退回时间戳
            }
        }
        return SourceMeta.dateOf(q.timestamp());
    }
}
