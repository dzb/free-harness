package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 自选股情绪（{@code get_sentiment}）— 把 {@code /api/sentiment/{market}} 的统计口径
 * 抽成 agent 工具。
 *
 * <p>基于**已有诊断**统计，**不触发新诊断**；还没诊断过的自选计数在 {@code missingDiag}，
 * 并提示可用 {@code run_diagnosis} 补齐。
 */
public final class PortfolioSentimentAbility implements Ability {

    private final java.util.function.Function<String, List<String>> watchlistOf;
    private final java.util.function.BiFunction<String, Integer, List<Map<String, Object>>> historyOf;

    @Inject
    public PortfolioSentimentAbility(AccountStore accounts, JsonlDiagnosisStore store) {
        this(id -> accounts != null ? new java.util.ArrayList<>(accounts.watchlist(id))
                : List.<String>of(),
            (code, limit) -> store != null ? store.query(code, limit) : List.of());
    }

    /** 纯逻辑构造（单测注入假数据；两个 store 都是 final，不能子类化）。 */
    PortfolioSentimentAbility(
            java.util.function.Function<String, List<String>> watchlistOf,
            java.util.function.BiFunction<String, Integer, List<Map<String, Object>>> historyOf) {
        this.watchlistOf = watchlistOf;
        this.historyOf = historyOf;
    }

    @Override public String id() { return "portfolio-sentiment"; }

    @Override public String title() { return "自选股情绪"; }

    @Override public String whenToUse() {
        return "用户问「大盘/自选情绪如何」「大家偏多还是偏空」时，基于**已有诊断**做统计。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("get_sentiment")
            .description("**用户问「大盘/自选股情绪如何、偏多还是偏空」时用这个**；"
                + "不要用板块热点（get_sector_hot）或新闻搜索代替。"
                + "自选股情绪统计（**基于已有诊断**，不触发新诊断）。"
                + "返回偏多/偏空/中性只数与比例，以及尚未诊断过的只数（可用 run_diagnosis 补齐）。")
            .param("market", "string", false, "市场（默认 CN）")
            .param("account", "string", false, "账户（默认 default）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                String account = args != null && args.getString("account") != null
                    ? args.getString("account").strip() : AccountStore.DEFAULT_ID;
                return report(account);
            })
            .build());
    }

    /** 统计实现（纯聚合，单测可直接调）。 */
    Map<String, Object> summarize(String account) {
        var stocks = watchlistOf != null ? watchlistOf.apply(account) : List.<String>of();
        int bullish = 0;
        int bearish = 0;
        int neutral = 0;
        int missing = 0;
        String asOf = null;
        for (String code : stocks) {
            var history = historyOf != null ? historyOf.apply(code, 1) : List.<Map<String, Object>>of();
            if (history.isEmpty()) { missing++; continue; }
            var latest = history.get(0);
            String dec = latest.get("decision") != null ? String.valueOf(latest.get("decision")) : "";
            if ("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) bullish++;
            else if ("SELL".equals(dec) || "UNDERWEIGHT".equals(dec)) bearish++;
            else neutral++;
            String date = latest.get("date") != null ? String.valueOf(latest.get("date")) : null;
            if (date != null && (asOf == null || date.compareTo(asOf) > 0)) asOf = date;
        }
        int total = bullish + bearish + neutral;
        var m = new LinkedHashMap<String, Object>();
        m.put("market", Market.CN.name());
        m.put("account", account);
        m.put("total", total);
        m.put("bullish", bullish);
        m.put("bearish", bearish);
        m.put("neutral", neutral);
        m.put("bullishPct", total > 0 ? Math.round(bullish * 1000.0 / total) / 10.0 : 0.0);
        m.put("missingDiag", missing);
        m.put("asOf", asOf != null ? asOf
            : com.jujin.harness.market.TimeUtils.nowCn().toString());
        return m;
    }

    /** 工具返回（文本）。 */
    String report(String account) {
        var m = summarize(account);
        var sb = new StringBuilder();
        sb.append("{\"market\":\"").append(m.get("market")).append("\",\"account\":\"")
          .append(m.get("account")).append("\",\"total\":").append(m.get("total"))
          .append(",\"bullish\":").append(m.get("bullish"))
          .append(",\"bearish\":").append(m.get("bearish"))
          .append(",\"neutral\":").append(m.get("neutral"))
          .append(",\"bullishPct\":").append(m.get("bullishPct"))
          .append(",\"missingDiag\":").append(m.get("missingDiag"))
          .append(",\"asOf\":\"").append(m.get("asOf")).append('"');
        if (((Number) m.get("missingDiag")).intValue() > 0) {
            sb.append(",\"hint\":\"有 ").append(m.get("missingDiag"))
              .append(" 只自选还没诊断过，可用 run_diagnosis 补齐\"");
        }
        sb.append('}');
        return sb.toString();
    }
}
