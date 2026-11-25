package com.jujin.harness.market.handler;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.collector.CorporateEventSyncService;
import com.jujin.harness.market.collector.AdjustmentFactorSyncService;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.KLineStore;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 复权因子 / 公司事件路由（V3 事件法因子域）：因子事件 / 覆盖账本 / 事件同步·审计·导入。 */
public final class FactorEventHandlers {

    private FactorEventHandlers() {}

    /** 复权因子被重写 → 历史前复权价变化 → 旧因子面板失效。 */
    private static void bumpPanelRevisionIfRewritten(int factorRows) {
        if (factorRows <= 0) return;
        com.jujin.harness.kernel.FactorPanelRevision.bump(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
    }

    /**
     * GET/POST /api/data/factors/{code} — 开放复权因子事件机制。
     *
     * <p>GET：查询该股已录入的除权除息事件与因子状态。
     * POST：body 传事件数组（任意来源/手动），写入事件表并立即生成
     * 每日因子 — 传事件参数即可完成某只股票的复权。
     *
     * <pre>
     * POST /api/data/factors/600183
     * [{"exDate":"2026-06-05","dividendPerShare":0.8,"perShareBonus":0,
     *   "allotmentRatio":0,"allotmentPrice":0}]
     * </pre>
     */
    public static final class FactorEvents implements RouteHandler {
        private final CorporateEventStore eventStore;
        private final AdjustmentFactorSyncService factorSync;
        private final AdjustmentFactorStore factorStore;
        public FactorEvents(@Inject CorporateEventStore eventStore,
                            @Inject AdjustmentFactorSyncService factorSync,
                            @Inject AdjustmentFactorStore factorStore) {
            this.eventStore = eventStore;
            this.factorSync = factorSync;
            this.factorStore = factorStore;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code");
            String norm = TickerNormalizer.normalize(code, Market.CN);
            if (norm.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "无法识别的股票代码: " + code)); return;
            }
            code = norm;
            if ("POST".equalsIgnoreCase(ctx.method())) {
                String mode = queryParam(ctx, "mode");
                if ("ratio".equalsIgnoreCase(mode)) {
                    // 强制比值法重算（无视事件表）— 恢复完整因子的重算入口
                    int factors = factorSync.forceSyncFromRatio(code);
                    bumpPanelRevisionIfRewritten(factors);
                    ctx.sendJson(200, Map.of("code", code, "mode", "ratio",
                        "factorsGenerated", factors));
                    return;
                }
                String body = ctx.bodyText();
                if (body == null || body.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "body 为空 — 传事件 JSON 数组"));
                    return;
                }
                var arr = JsonUtils.parseArray(body);
                if (arr == null || arr.isEmpty()) {
                    ctx.sendJson(400, Map.of("error", "事件数组为空"));
                    return;
                }
                var events = new ArrayList<CorporateEventStore.CorporateEvent>();
                for (int i = 0; i < arr.size(); i++) {
                    var it = arr.getObject(i);
                    if (it == null) continue;
                    events.add(new CorporateEventStore.CorporateEvent(
                        LocalDate.parse(it.getString("exDate")),
                        it.getBigDecimal("dividendPerShare"),
                        it.getBigDecimal("perShareBonus"),
                        it.getBigDecimal("allotmentRatio"),
                        it.getBigDecimal("allotmentPrice"),
                        "manual"));
                }
                int written = eventStore.upsertEvents(code, Market.CN, events);
                int factors = factorSync.syncFromEvents(code);
                bumpPanelRevisionIfRewritten(factors);
                ctx.sendJson(200, Map.of("code", code, "eventsWritten", written,
                    "factorsGenerated", factors));
                return;
            }
            // GET — 事件 + 因子状态
            var events = eventStore.events(code, Market.CN);
            var out = new ArrayList<Map<String, Object>>();
            for (var e : events) {
                out.add(Map.of("exDate", e.exDate().toString(),
                    "dividendPerShare", e.dividendPerShare(),
                    "perShareBonus", e.perShareBonus(),
                    "allotmentRatio", e.allotmentRatio(),
                    "allotmentPrice", e.allotmentPrice(),
                    "source", e.source()));
            }
            ctx.sendJson(200, Map.of("code", code,
                "events", out,
                "factorCount", factorStore.count(code, Market.CN)));
        }
    }

    /** GET /api/data/coverage[?asOf=YYYY-MM-DD] — 落后清单（最新事实层交易日早于 asOf）。 */
    /**
     * GET /api/data/coverage[?market=CN][&code=][&asOf=]
     *
     * <p>两种口径并存：
     * <ul>
     *   <li><b>覆盖与缺口</b>（新增，主口径）：`universe` / `kline{earliest,latest,covered,total,gaps}`
     *       / `fundamentals` / `news` / `fundflow` / `announcements`——只读账本，不做逐股全表扫描；
     *       缺口清单给前 {@value CoverageService#MAX_GAP_ENTRIES} 条 + 总数。</li>
     *   <li><b>落后清单</b>（原有，保留向后兼容）：`asOf` / `missing` / `codes`。</li>
     * </ul>
     */
    public static final class Coverage implements RouteHandler {
        private final KLineStore repo;
        private final com.jujin.harness.market.service.CoverageService coverage;

        public Coverage(@Inject KLineStore repo,
                        @Inject com.jujin.harness.market.service.CoverageService coverage) {
            this.repo = repo;
            this.coverage = coverage;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                String code = queryParam(ctx, "code");
                String market = queryParam(ctx, "market");
                var report = coverage.report(market, code != null && !code.isBlank() ? code.trim() : null);

                String asOfRaw = queryParam(ctx, "asOf");
                LocalDate asOf = asOfRaw != null && !asOfRaw.isBlank()
                    ? LocalDate.parse(asOfRaw)
                    : TradingCalendar.adjustToLastTradingDay(
                        com.jujin.harness.market.TimeUtils.nowCn(), Market.CN);
                var missing = repo.coverageMissingBefore(Market.CN, KLineStore.Period.DAILY, asOf);
                // 体积上限：全市场 5533 条明细曾让响应到 569KB——只给前 50 条，总数照实给
                final int limit = 50;
                var list = new ArrayList<Map<String, Object>>(Math.min(missing.size(), limit));
                for (var r : missing) {
                    if (list.size() >= limit) break;
                    var m = new HashMap<String, Object>();
                    m.put("code", r.code());
                    m.put("firstDate", r.firstDate() != null ? r.firstDate().toString() : null);
                    m.put("lastDate", r.lastDate() != null ? r.lastDate().toString() : null);
                    m.put("bars", r.bars());
                    m.put("factorFirstDate", r.factorFirstDate() != null ? r.factorFirstDate().toString() : null);
                    m.put("factorLastDate", r.factorLastDate() != null ? r.factorLastDate().toString() : null);
                    m.put("factorVersion", r.factorVersion());
                    list.add(m);
                }
                var out = new java.util.LinkedHashMap<String, Object>(report);
                out.put("asOf", asOf.toString());
                out.put("missing", missing.size());
                out.put("codes", list);
                if (missing.size() > list.size()) {
                    out.put("truncated", true);
                    out.put("returned", list.size());
                }
                ctx.sendJson(200, out);
            } catch (java.time.format.DateTimeParseException e) {
                ctx.sendJson(400, Map.of("error", "非法日期: " + e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", com.jujin.harness.market.DataUtils.errorMessage(e)));
            }
        }
    }

    /** POST /api/data/events/sync?code=600519 — hithink 事件→事件表→本地重建因子。 */
    public static final class EventSync implements RouteHandler {
        private final CorporateEventSyncService sync;
        public EventSync(@Inject CorporateEventSyncService sync) { this.sync = sync; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null || code.isBlank()) {
                ctx.sendJson(400, Map.of("error", "code required"));
                return;
            }
            int n = sync.syncFromHithink(TickerNormalizer.normalize(code));
            ctx.sendJson(200, Map.of("code", code, "rebuiltFactors", n));
        }
    }

    /** GET /api/data/events/audit?code=600519 — 事件源质量评估（事件法 vs 比值法）。 */
    public static final class EventAudit implements RouteHandler {
        private final CorporateEventSyncService sync;
        public EventAudit(@Inject CorporateEventSyncService sync) { this.sync = sync; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            if (code == null || code.isBlank()) {
                ctx.sendJson(400, Map.of("error", "code required"));
                return;
            }
            ctx.sendJson(200, sync.evaluate(TickerNormalizer.normalize(code)));
        }
    }

    /**
     * POST /api/data/events/import
     * body: {"source":"hithink-dump","events":[{"code":"600519","exDate":"2026-06-26",
     *        "dividendPerShare":28.02423,"perShareBonus":0,"allotmentRatio":0,"allotmentPrice":0}, ...]}
     * 批量写入 corporate_events（幂等，同 code+ex_date 覆盖）；<b>只建事件层、不重建因子</b>
     * （官方 dump 为权威观测源；因子口径维持比值逐日，见 data-layer-v3.md）。
     */
    public static final class EventsImport implements RouteHandler {
        private final CorporateEventStore eventStore;
        public EventsImport(@Inject CorporateEventStore eventStore) { this.eventStore = eventStore; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String body = ctx.bodyText();
            if (body == null || body.isBlank()) {
                ctx.sendJson(400, Map.of("error", "body 为空"));
                return;
            }
            var root = JsonUtils.parseObject(body);
            if (root == null) {
                ctx.sendJson(400, Map.of("error", "JSON 解析失败"));
                return;
            }
            String source = root.getString("source");
            if (source == null || source.isBlank()) source = "import";
            var arr = root.getArray("events");
            if (arr == null || arr.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "events 数组为空"));
                return;
            }
            var byCode = new LinkedHashMap<String, List<CorporateEventStore.CorporateEvent>>();
            for (int i = 0; i < arr.size(); i++) {
                var it = arr.getObject(i);
                if (it == null) continue;
                String code = it.getString("code");
                if (code == null || code.isBlank()) continue;
                byCode.computeIfAbsent(code, k -> new ArrayList<>()).add(
                    new CorporateEventStore.CorporateEvent(
                        LocalDate.parse(it.getString("exDate")),
                        it.getBigDecimal("dividendPerShare"),
                        it.getBigDecimal("perShareBonus"),
                        it.getBigDecimal("allotmentRatio"),
                        it.getBigDecimal("allotmentPrice"),
                        source));
            }
            int written = 0;
            var perCode = new HashMap<String, Integer>();
            for (var en : byCode.entrySet()) {
                int n = eventStore.upsertEvents(en.getKey(), Market.CN, en.getValue());
                written += n;
                perCode.put(en.getKey(), en.getValue().size());
            }
            ctx.sendJson(200, Map.of("status", "ok", "source", source,
                "codes", byCode.size(), "eventsWritten", written, "perCode", perCode));
        }
    }
}
