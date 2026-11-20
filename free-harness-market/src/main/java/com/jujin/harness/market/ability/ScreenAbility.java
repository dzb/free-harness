package com.jujin.harness.market.ability;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.screener.ScoringSignal;
import com.jujin.harness.market.screener.StockScreener;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全市场筛选能力（{@code screen_stocks}）。
 *
 * <p>此前 {@code /api/screen} 有实现但**故意不露给 agent**（5500 只快照在工具循环里太重）。
 * 既然要露，就必须控成本：
 * <ul>
 *   <li>全市场快照结果**进程内缓存 60s**——同一轮对话里换 criteria/limit 不重复拉；</li>
 *   <li>返回只给前 {@code limit} 只（默认 10、上限 20），原始 5500 条快照绝不进工具返回。</li>
 * </ul>
 */
public final class ScreenAbility implements Ability {

    private static final Logger LOG = LoggerFactory.getLogger(ScreenAbility.class);

    /** 快照缓存时长（同一轮对话多次筛选不重复拉全市场）。 */
    static final long CACHE_TTL_MS = 60_000L;
    /** 返回条数上限。 */
    static final int MAX_LIMIT = 20;
    static final int DEFAULT_LIMIT = 10;

    private final QuoteService quotes;
    private final StockScreener screener;
    private final AccountStore accounts;

    /** 缓存：上次全市场筛选信号 + 抓取时间 + 扫描只数。 */
    private volatile List<ScoringSignal> cachedSignals;
    private volatile int cachedScanned;
    private volatile long cachedAt;
    /** 抓取计数（单测证明"两次调用只拉一次快照"）。 */
    private volatile int snapshotFetches;

    @Inject
    public ScreenAbility(QuoteService quotes,
                         @Inject("maGoldenCross") StockScreener screener,
                         AccountStore accounts) {
        this.quotes = quotes;
        this.screener = screener;
        this.accounts = accounts;
    }

    @Override public String id() { return "screen"; }

    @Override public String title() { return "全市场筛选"; }

    @Override public String whenToUse() {
        return "用户问「今天有哪些票突破/金叉/值得看」时做全市场筛选。"
            + "单次约 2–5 秒（全市场快照），结果自动截断。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("screen_stocks")
            .description("全市场筛选（**全市场快照，单次约 2–5 秒**；结果自动截断为 limit 只）。"
                + "用于「今天有哪些票突破/金叉」这类问题。同一轮对话内结果缓存 60 秒。"
                + "只做筛选，不构成买入建议。")
            .param("criteria", "string", false, "筛选条件（目前支持 maGoldenCross，默认它）")
            .param("market", "string", false, "市场（默认 CN）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 20）")
            .readOnly().timeoutMs(60_000)
            .executor(args -> {
                String criteria = args != null && args.getString("criteria") != null
                    ? args.getString("criteria").strip() : "maGoldenCross";
                if (!"maGoldenCross".equals(criteria)) {
                    return "不支持的 criteria: " + criteria + "（目前仅 maGoldenCross）";
                }
                String market = args != null && args.getString("market") != null
                    ? args.getString("market").strip().toUpperCase() : "CN";
                if (!"CN".equals(market)) return "目前只支持 CN 市场";
                int limit = DEFAULT_LIMIT;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(MAX_LIMIT, raw));
                return screen(criteria, limit);
            })
            .build());
    }

    /** 执行筛选（缓存命中不重新拉快照）；返回给模型读的文本。 */
    String screen(String criteria, int limit) {
        List<ScoringSignal> signals;
        boolean cached;
        int scanned;
        try {
            signals = signalsOrRefresh();
            cached = System.currentTimeMillis() - cachedAt <= CACHE_TTL_MS && snapshotFetches > 1;
            scanned = cachedScanned;
        } catch (Exception e) {
            String why = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            LOG.warn("[screen] 全市场快照失败: {}", why);
            return "筛选失败（全市场快照不可用）: " + why;
        }
        var sb = new StringBuilder();
        sb.append("{\"criteria\":\"").append(criteria).append("\",\"scanned\":").append(scanned)
          .append(",\"matched\":").append(signals.size())
          .append(",\"cached\":").append(cached)
          .append(",\"stocks\":[");
        int n = Math.min(limit, signals.size());
        for (int i = 0; i < n; i++) {
            var s = signals.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"code\":\"").append(s.code()).append("\",\"signal\":\"")
              .append(s.screenerName()).append("\",\"reason\":\"")
              .append(escape(s.reason())).append("\",\"score\":").append(s.score()).append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    /** 缓存命中直接返回；否则拉全市场快照并筛选。 */
    private synchronized List<ScoringSignal> signalsOrRefresh() throws Exception {
        long now = System.currentTimeMillis();
        List<ScoringSignal> cur = cachedSignals;
        if (cur != null && now - cachedAt <= CACHE_TTL_MS) return cur;

        var codes = accounts != null ? new ArrayList<>(accounts.universe()) : new ArrayList<String>();
        if (codes.isEmpty()) throw new IllegalStateException(
            "股票 universe 为空（未采集 stock_info 索引）——先跑一次数据采集再筛选");
        var snapshot = quotes.snapshotBatch(codes);
        snapshotFetches++;
        var quotesList = new ArrayList<StockQuote>(snapshot.values());
        var signals = new ArrayList<>(screener.screen(quotesList));
        signals.sort((a, b) -> b.score().compareTo(a.score()));
        cachedSignals = signals;
        cachedScanned = quotesList.size();
        cachedAt = System.currentTimeMillis();
        LOG.info("[screen] 全市场快照 {} 只 → 命中 {}（下次 60s 内复用）", cachedScanned, signals.size());
        return signals;
    }

    /** 单测/运维观察：全市场快照被真正拉了几次。 */
    int snapshotFetches() { return snapshotFetches; }

    private static String escape(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** 结构化结果（供单测断言形状）。 */
    static Map<String, Object> compact(String criteria, int scanned, List<ScoringSignal> signals,
                                       boolean cached, int limit) {
        var m = new LinkedHashMap<String, Object>();
        m.put("criteria", criteria);
        m.put("scanned", scanned);
        m.put("matched", signals.size());
        m.put("cached", cached);
        var list = new ArrayList<Map<String, Object>>();
        int n = Math.min(Math.min(limit, MAX_LIMIT), signals.size());   // 上限硬钳在形状函数里
        for (var s : signals.subList(0, n)) {
            list.add(Map.of("code", s.code(), "signal", s.screenerName(),
                "score", s.score(), "reason", s.reason() == null ? "" : s.reason()));
        }
        m.put("stocks", list);
        return m;
    }
}
