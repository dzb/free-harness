package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;

import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.MetricEvent;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseFilter;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 批量因子管道 — 用批量 I/O + 并行计算替代逐股票顺序评分。
 *
 * <h3>设计</h3>
 * <pre>
 * Phase 1: 批量加载 K 线和基本面（2 次 DB 查询代替 5000×n 次）
 * Phase 2: 内存过滤（ST/流动性/门禁）— 零 DB 查询
 * Phase 3: 并行计算因子（虚拟线程，每代码独立）
 * Phase 4: 排序输出
 * </pre>
 *
 * <p>引用计数释放：Phase 3 并行计算完成后，不再需要的批量数据自动被 GC 回收。
 *
 * <p>Zipline 风格的因子 DAG 在 FactorEngine 内部（客观因子 → 策略分），
 * 本类管理的是 "数据加载 → 过滤 → 计算 → 排序" 这一层。
 */
public final class BatchFactorPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(BatchFactorPipeline.class);

    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final FactorEngine factorEngine;
    private final StockInfoIndex stockInfoIndex;
    private final SectorHeatService sectorHeatService;
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;
    private final EventBus eventBus;
    /** 因子面板 — 默认关闭；打开后同一 (date, lag) 的稳定因子跨策略复用。 */
    private final FactorPanelStore panelStore;

    /** 共享因子缓存 — 同一日期多策略复用。 */
    private static final FactorCache FACTOR_CACHE = FactorCache.GLOBAL;

    /** 因子计算的最大回溯天数。动量策略需更短窗口，价值策略需更长。 */
    private static final int MAX_LOOKBACK_DAYS = 400;

    @Inject
    public BatchFactorPipeline(KLineStore klineStore,
                                FundamentalsStore finDataStore,
                                FactorEngine factorEngine,
                                StockInfoIndex stockInfoIndex,
                                SectorHeatService sectorHeatService,
                                EventBus eventBus,
                                com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this(klineStore, finDataStore, factorEngine, stockInfoIndex,
            sectorHeatService, eventBus, FactorPanelStore.fromEnvironment(), industryHistory);
    }

    /** 测试用：可注入临时面板目录/开关。 */
    BatchFactorPipeline(KLineStore klineStore,
                        FundamentalsStore finDataStore,
                        FactorEngine factorEngine,
                        StockInfoIndex stockInfoIndex,
                        SectorHeatService sectorHeatService,
                        EventBus eventBus,
                        FactorPanelStore panelStore,
                        com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.factorEngine = factorEngine;
        this.stockInfoIndex = stockInfoIndex;
        this.sectorHeatService = sectorHeatService;
        this.industryHistory = industryHistory;
        this.eventBus = eventBus;
        this.panelStore = panelStore;
    }

    /**
     * 批量计算全市场股票评分。
     *
     * @return 按策略分降序排列的评分列表
     */
    public List<Map.Entry<StockScore, Double>> computeAsOf(LocalDate asOf, ScoringProfile def) {
        return computeAsOf(asOf, StrategyScoringPolicy.forProfile(def), 90);
    }

    public List<Map.Entry<StockScore, Double>> computeAsOf(LocalDate asOf, StrategyScoringPolicy policy) {
        return computeAsOf(asOf, policy, 90);
    }

    /**
     * 批量计算全市场股票评分。
     *
     * @param publishLagDays 基本面出版延迟（天），按策略配置传入
     * @return 按策略分降序排列的评分列表
     */
    public List<Map.Entry<StockScore, Double>> computeAsOf(LocalDate asOf, ScoringProfile def,
                                                           int publishLagDays) {
        return computeAsOf(asOf, StrategyScoringPolicy.forProfile(def), publishLagDays);
    }

    public List<Map.Entry<StockScore, Double>> computeAsOf(LocalDate asOf, StrategyScoringPolicy policy,
                                                           int publishLagDays) {
        long t0 = System.nanoTime();
        valueClassMissing.set(0);
        valueClassOutOfRange.set(0);

        // ══ Phase 0: 因子面板命中/惰性构建 → 跳过普通批量路径 ══
        if (panelStore.enabled() && panelEligible(asOf) && policy.panelGate() != null) {
            var panel = ensurePanel(asOf, publishLagDays);
            if (panel != null) {
                return finish(scoreFromPanel(panel, policy, asOf), t0);
            }
        }

        // ══ Phase 1: 批量 I/O ══
        LOG.info("BatchFactor: loading kline batch for {}", asOf);
        // 必须与逐股路径同口径：BatchFactorPipeline 曾直读原始价(NONE)，而 FactorEngine 走 QFQ，
        // 同一策略两条流水线算出不同因子/不同排名（2026-11-01 修）。
        var klineBatch = klineStore.batchQuery(Market.CN, KLineStore.Period.DAILY,
            asOf.minusDays(MAX_LOOKBACK_DAYS), asOf, KLineStore.ADJUST_QFQ, asOf);

        LOG.info("BatchFactor: kline batch loaded {} stocks × {} bars ({}ms)",
            klineBatch.stockCount(), klineBatch.totalRows(),
            (System.nanoTime() - t0) / 1_000_000);

        // 基本面预加载（批量查询所有股票；按 asOf 时点宇宙成员对齐，避免幸存者偏差）
        var memberCodes = new java.util.HashSet<>(stockInfoIndex.allCnCodes(asOf));
        var allCodes = klineBatch.codes().stream()
            .filter(memberCodes::contains)
            .filter(c -> stockInfoIndex.getIdentity(c, asOf) != null)
            .toList();

        // ══ Phase 2: 过滤（内存中，零 DB） ══
        var filtered = new ArrayList<String>(allCodes.size());
        int st = 0, illiquid = 0, gateFail = 0, bseExcluded = 0;
        for (String code : allCodes) {
            var id = stockInfoIndex.getIdentity(code, asOf);
            if (id == null) continue;
            if (policy.excludeBse() && UniverseFilter.isBseCode(code)) {
                bseExcluded++;
                continue;
            }
            // ST 过滤（纯名称检查，零 IO）
            if (UniverseFilter.isStStock(id.name())) { st++; continue; }
            // 流动性过滤（使用批量 K 线数据）
            if (!UniverseFilter.isLiquid(code, asOf, klineBatch.forCode(code))) { illiquid++; continue; }
            // 门禁过滤（使用批量数据+fundamentals）
            if (!qualityGateOk(policy, code, klineBatch, asOf, publishLagDays)) { gateFail++; continue; }
            filtered.add(code);
        }

        LOG.info("BatchFactor: filter {}→{} (st={} bseExcluded={} illiquid={} gateFail={})",
            allCodes.size(), filtered.size(), st, bseExcluded, illiquid, gateFail);

        // ══ Phase 3: 并行计算因子 ══
        var scored = computeFactorsParallel(filtered, klineBatch, asOf, policy, publishLagDays);

        // ══ Phase 4: 行业标准化(价值) + 排序 ══
        // 与顺序管线同一口径（IndustryScoreNormalizer），否则价值回测排名失真。
        // 归一化开关由 policy 的 TradingStrategy capability 提供（applyIndustryNormalization），
        // 新增策略无需在宿主按 id 同步此处。
        List<Map.Entry<StockScore, Double>> ranked = scored;
        if (policy.applyIndustryNormalization()) {
            ranked = IndustryScoreNormalizer.normalize(scored,
                code -> sectorHeatService.getConceptTags(code, asOf));
        }
        ranked.sort(java.util.Comparator
            .comparingDouble((Map.Entry<StockScore, Double> e) -> e.getValue()).reversed()
            .thenComparing(e -> e.getKey().code()));

        return finish(ranked, t0);
    }

    /** 统一收尾：日志 + 指标事件（冷路径与面板路径共用）。 */
    private void countValueReject(GateRules.ValueClassReject reason) {
        if (reason.missing()) valueClassMissing.incrementAndGet();
        else valueClassOutOfRange.incrementAndGet();
    }

    /** 最近一次批量评分的价值门禁拒绝构成。 */
    public int lastValueClassMissingCount() { return valueClassMissing.get(); }
    public int lastValueClassOutOfRangeCount() { return valueClassOutOfRange.get(); }

    private List<Map.Entry<StockScore, Double>> finish(
            List<Map.Entry<StockScore, Double>> ranked, long t0) {
        long duration = (System.nanoTime() - t0) / 1_000_000;
        LOG.info("BatchFactor: {} stocks scored in {}ms (value-gate missing={}, outOfRange={})",
            ranked.size(), duration, valueClassMissing.get(), valueClassOutOfRange.get());
        if (eventBus != null) {
            eventBus.publishEvent(new MetricEvent.DataCollectionComplete(ranked.size(), duration));
        }
        return ranked;
    }

    // ═══════════════════════════════════════════════════════════════
    // Factor panel
    // ═══════════════════════════════════════════════════════════════

    public boolean panelEnabled() { return panelStore.enabled(); }
    public String panelVersion() { return FactorPanelStore.PANEL_VERSION; }
    public String panelRevision() { return panelStore.revision(); }
    public java.nio.file.Path panelRoot() { return panelStore.root(); }

    /**
     * 面板清理（运维底线）：旧版本/旧修订目录 + 当前修订按 {@code maxBytes} 裁剪。
     * 见 {@link FactorPanelStore#cleanup(long)}；回测/采集运行中返回 skipped。
     */
    public Map<String, Object> cleanupPanels(long maxBytes) {
        return panelStore.cleanup(maxBytes);
    }

    /**
     * 面板只服务**已收盘的历史交易日**。
     *
     * <p>当日（含盘中）K 线尚未定稿：若固化成面板，盘后收盘价/修正落地后，
     * 旧面板会与"实时读库重算"分叉，而修订号 bump 只覆盖深补/导入/复权重写。
     * 因此 asOf 不早于今天时一律走实时计算（单日成本与关闭面板相同）。
     */
    static boolean panelEligible(LocalDate asOf) {
        return asOf != null && asOf.isBefore(TimeUtils.nowCn());
    }

    /**
     * 确保某日面板存在：命中直接返回；未命中则批量装载一次并落盘。
     *
     * <p>供单策略冷路径、预构建 API、多策略编排共用。面板关闭或构建失败返回 null，
     * 调用方回退到普通批量路径；面板失败绝不让回测失败。
     */
    public FactorPanel ensurePanel(LocalDate asOf, int publishLagDays) {
        if (!panelStore.enabled() || !panelEligible(asOf)) return null;
        String universeFp = stockInfoIndex.universeFingerprint(asOf);
        var cached = panelStore.load(asOf, publishLagDays, universeFp);
        if (cached.isPresent()) {
            FactorPanelMetrics.hit();
            LOG.info("BatchFactor: panel hit {} rows for {} (lag={})",
                cached.get().size(), asOf, publishLagDays);
            return cached.get();
        }
        FactorPanelMetrics.miss();
        try {
            long t0 = System.nanoTime();
            var batch = klineStore.batchQuery(Market.CN, KLineStore.Period.DAILY,
                asOf.minusDays(MAX_LOOKBACK_DAYS), asOf, KLineStore.ADJUST_QFQ, asOf);
            var members = new java.util.HashSet<>(stockInfoIndex.allCnCodes(asOf));
            var codes = batch.codes().stream()
                .filter(members::contains)
                .filter(c -> stockInfoIndex.getIdentity(c, asOf) != null)
                .toList();
            var panel = buildPanel(codes, batch::forCode, asOf, publishLagDays, null);
            boolean saved = panelStore.save(panel);
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (saved) {
                FactorPanelMetrics.built(ms, panel.size());
                LOG.info("BatchFactor: panel ensured {} rows for {} in {}ms",
                    panel.size(), asOf, ms);
            } else {
                LOG.warn("BatchFactor: panel 写入被拒绝/失败 {} (rev mismatch?)", asOf);
            }
            return panel.rows().isEmpty() ? null : panel;
        } catch (Exception e) {
            FactorPanelMetrics.error();
            LOG.warn("FactorPanel: build failed for {} — 回退普通批量路径: {}",
                asOf, e.getMessage());
            return null;
        }
    }

    /**
     * 批量确保多日面板 — 用**滚动 K 线窗口**，只对日期差量补查，不再逐日重载 400 日全市场。
     *
     * <p>冷启动从首日一次装载；之后每推进一个评分日，只查 {@code (loadedThrough, date]}
     * 这段新数据（通常 5–20 个交易日，约几万行），裁掉 400 日以前的数据再构建面板。
     * 129 个评分日的面板构建从 ~40min 降到分钟级。
     *
     * @param onDate 每完成一个日期回调（用于 job 进度），可为 null
     * @return 实际新建的面板数（命中不计）
     */
    public int ensurePanels(List<LocalDate> dates, int publishLagDays,
                            java.util.function.Consumer<LocalDate> onDate) {
        if (!panelStore.enabled() || dates == null || dates.isEmpty()) return 0;
        var ordered = dates.stream().distinct().sorted().toList();
        // 财报按需延迟到第一个真正缺失的面板日再全量装载：全热时一次都不读
        // （审计跨模块：ensurePanels 旧实现先 loadAllRows 再查缓存，K 策略各读一遍全表）。
        Map<String, List<com.jujin.harness.market.store.FinDataEntity>> allFundamentals = null;
        boolean fundamentalsLoaded = false;
        KLineWindow window = null;
        int built = 0;
        for (LocalDate d : ordered) {
            if (onDate != null) onDate.accept(d);
            if (!panelEligible(d)) {
                LOG.info("BatchFactor: panel skip {} — 当日数据未定稿，走实时计算", d);
                continue;
            }
            if (panelStore.exists(d, publishLagDays, stockInfoIndex.universeFingerprint(d))) {
                FactorPanelMetrics.hit();
                continue;
            }
            FactorPanelMetrics.miss();
            try {
                if (!fundamentalsLoaded) {
                    fundamentalsLoaded = true;
                    allFundamentals = finDataStore.loadAllRows();
                    if (allFundamentals.isEmpty()) {
                        LOG.warn("FactorPanel: 基本面预加载为空 — 回退逐股查询");
                        allFundamentals = null;
                    }
                }
                long t0 = System.nanoTime();
                if (window == null) {
                    var batch = klineStore.batchQuery(Market.CN, KLineStore.Period.DAILY,
                        d.minusDays(MAX_LOOKBACK_DAYS), d, KLineStore.ADJUST_QFQ, d);
                    window = new KLineWindow();
                    window.append(batch);
                    window.loadedThrough = d;
                } else if (d.isAfter(window.loadedThrough)) {
                    // PIT 锚定日从旧 loadedThrough 变为 d：用复权因子比值重锚窗口内**所有**旧 code：
                    // ratio = anchor(old)/anchor(d)（仅依赖因子，停牌/无重叠 bar 也能正确重锚；
                    // 任一锚缺失则移除该 code 避免混锚），再追加 gap 新 bar（新上市 code 可加入）。
                    LocalDate oldDate = window.loadedThrough;
                    var oldAnchors = klineStore.anchorFactors(Market.CN, oldDate);
                    var newAnchors = klineStore.anchorFactors(Market.CN, d);
                    window.reanchor(oldAnchors, newAnchors);
                    var gap = klineStore.batchQuery(Market.CN, KLineStore.Period.DAILY,
                        oldDate.plusDays(1), d, KLineStore.ADJUST_QFQ, d);
                    window.append(gap);
                    window.loadedThrough = d;
                }
                window.trimBefore(d.minusDays(MAX_LOOKBACK_DAYS));
                var members = new java.util.HashSet<>(stockInfoIndex.allCnCodes(d));
                var codes = window.codes().stream()
                    .filter(members::contains)
                    .filter(c -> stockInfoIndex.getIdentity(c, d) != null)
                    .toList();
                var panel = buildPanel(codes, window::bars, d, publishLagDays, allFundamentals);
                boolean saved = panelStore.save(panel);
                long ms = (System.nanoTime() - t0) / 1_000_000;
                if (saved) {
                    FactorPanelMetrics.built(ms, panel.size());
                    built++;
                    LOG.info("BatchFactor: panel ensured {} rows for {} in {}ms (window {} codes)",
                        panel.size(), d, ms, window.codes().size());
                } else {
                    LOG.warn("BatchFactor: panel 写入被拒绝/失败 {} (rev mismatch?)", d);
                }
            } catch (Exception e) {
                FactorPanelMetrics.error();
                LOG.warn("FactorPanel: build failed for {} — 中止批量构建: {}",
                    d, e.getMessage());
                throw new IllegalStateException("面板构建失败: " + d, e);
            }
        }
        LOG.info("BatchFactor: ensurePanels done — {} built / {} dates", built, ordered.size());
        return built;
    }

    /** 滚动 K 线窗口：按 code 保存最近 400 天 bars，增量 append + 前端 trim。 */
    private static final class KLineWindow {
        private final Map<String, ArrayList<KLineBar>> byCode = new HashMap<>();
        private LocalDate loadedThrough;

        void append(KLineStore.BatchResult batch) {
            for (String code : batch.codes()) {
                byCode.computeIfAbsent(code, k -> new ArrayList<>())
                    .addAll(batch.forCode(code));
            }
        }

        /** 因子比值重锚窗口内所有旧 code：ratio=oldAnchor/newAnchor；任一锚缺失移除该 code。 */
        void reanchor(Map<String, java.math.BigDecimal> oldAnchors,
                      Map<String, java.math.BigDecimal> newAnchors) {
            var it = byCode.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                String code = e.getKey();
                java.math.BigDecimal oldA = oldAnchors.get(code);
                java.math.BigDecimal newA = newAnchors.get(code);
                if (oldA == null || newA == null || oldA.signum() <= 0 || newA.signum() <= 0) {
                    it.remove(); // 任一锚缺失：移除该 code，避免混锚
                    continue;
                }
                java.math.BigDecimal ratio = oldA.divide(newA, 12,
                    java.math.RoundingMode.HALF_UP);
                if (ratio.compareTo(java.math.BigDecimal.ONE) != 0) {
                    var list = e.getValue();
                    for (int i = 0; i < list.size(); i++) {
                        var b = list.get(i);
                        list.set(i, new KLineStore.Bar(b.date(),
                            scale(b.open(), ratio), scale(b.high(), ratio),
                            scale(b.low(), ratio), scale(b.close(), ratio),
                            b.volume(), b.amount(), b.adjust()));
                    }
                }
            }
        }

        private static java.math.BigDecimal scale(java.math.BigDecimal v,
                                                   java.math.BigDecimal ratio) {
            if (v == null) return null;
            return v.multiply(ratio).setScale(4, java.math.RoundingMode.HALF_UP);
        }

        void trimBefore(LocalDate cutoff) {
            for (var list : byCode.values()) {
                list.removeIf(b -> b.date().isBefore(cutoff));
            }
        }

        List<KLineBar> bars(String code) {
            var list = byCode.get(code);
            return list != null ? list : List.of();
        }

        java.util.Set<String> codes() { return byCode.keySet(); }
    }

    /**
     * 为全市场构建稳定因子面板（只算 {@link FactorEngine#computeStable}，
     * 不含新闻/资金流/板块等瞬时因子）。
     *
     * <p>必须覆盖**所有** identity 可用的股票，不能只算当前策略过滤后的集合 —
     * 否则另一个策略命中面板时会缺行。
     */
    /**
     * 与 {@code FundamentalsStore.HISTORY_SQL} 相同的“截止日每季最后可见版本”口径。
     * rows 来自版本表，已按 report_date、visible_date 降序排列；同一报告日的旧版本
     * 必须保留，不能在第一次看到不可见的新版本时就跳过该季度。
     */
    static List<String> historyLines(List<FinDataEntity> rows, LocalDate asOf, int lag) {
        if (rows.isEmpty()) return List.of();
        var cutoff = asOf.minusDays(lag);
        var out = new ArrayList<String>(16);
        var selected = new java.util.HashSet<LocalDate>();
        for (var e : rows) {
            if (e.reportDate() == null || selected.contains(e.reportDate())) continue;
            // 实际首次观测日优先；没有观测/公告日的旧行仍按报告日 + lag 兜底，
            // 不能把 reportDate 直接当成可见日（会把 90 天滞后吃掉）。
            boolean visible;
            if (e.observedDate() != null) {
                visible = !e.observedDate().isAfter(asOf);
            } else if (e.publishDate() != null) {
                visible = !e.publishDate().isAfter(asOf);
            } else {
                visible = !e.reportDate().isAfter(cutoff);
            }
            if (!visible) continue;
            selected.add(e.reportDate());
            out.add(FundamentalsStore.formatAsJsonl(e));
            if (out.size() >= 16) break;
        }
        return out;
    }

    private FactorPanel buildPanel(List<String> codes,
                                   java.util.function.Function<String, List<KLineBar>> barsOf,
                                   LocalDate asOf, int lag,
                                   Map<String, List<FinDataEntity>> allFundamentals) {
        long t0 = System.nanoTime();
        var rows = new ConcurrentHashMap<String, FactorPanel.Row>();
        var failed = new java.util.concurrent.atomic.AtomicInteger();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (String code : codes) {
                futures.add(executor.submit(() -> {
                    try {
                        var id = stockInfoIndex.getIdentity(code, asOf);
                        if (id == null) return;
                        var bars = barsOf.apply(code);
                        if (bars.isEmpty()) return;

                        var fundLines = allFundamentals == null
                            ? finDataStore.queryHistory(code, asOf, lag, 16)
                            : historyLines(allFundamentals.getOrDefault(code, List.of()), asOf, lag);
                        var stable = factorEngine.computeStable(id, asOf, bars, fundLines);
                        var growth = factorEngine.growthDiagnostic(fundLines);
                        boolean has20 = bars.size() >= 20;
                        rows.put(code, new FactorPanel.Row(code, Map.copyOf(stable),
                            UniverseFilter.isLiquid(code, asOf, bars),
                            UniverseFilter.isStStock(id.name()),
                            UniverseFilter.isBseCode(code),
                            GateRules.valueQualityPass(fundLines),
                            GateRules.momentumQualityPass(fundLines),
                            has20,
                            has20 ? FactorEngine.momentumRaw20(bars) : 0,
                            has20 ? bars.get(Math.max(0, bars.size() - 20)).date() : null,
                            growth.computed() ? "" : growth.reason()));
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        LOG.debug("FactorPanel: row failed {}: {}", code, e.getMessage());
                    }
                }));
            }
            for (var f : futures) {
                try { f.get(); } catch (Exception e) { failed.incrementAndGet(); }
            }
        }

        LOG.info("BatchFactor: panel built {} rows ({} failed) in {}ms",
            rows.size(), failed.get(), (System.nanoTime() - t0) / 1_000_000);
        if (failed.get() > 0 && failed.get() * 10 > Math.max(1, codes.size())) {
            LOG.warn("BatchFactor: 面板 {} 行构建失败（总 {}），该日排名可能残缺 — 检查数据后重建",
                failed.get(), codes.size());
        }
        return new FactorPanel(FactorPanelStore.PANEL_VERSION, lag, asOf,
            panelStore.revision(), rows, stockInfoIndex.universeFingerprint(asOf));
    }

    /**
     * 从面板行恢复评分：门禁用快照，稳定因子来自面板，瞬时因子现算。
     * 逻辑与冷路径的「过滤 → 因子 → 分数」逐项对应。
     */
    private List<Map.Entry<StockScore, Double>> scoreFromPanel(FactorPanel panel,
                                                                StrategyScoringPolicy policy,
                                                                LocalDate asOf) {
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();
        int gatePassed = 0;
        var industryAsOf = industryHistory != null
            ? industryHistory.snapshotAt(asOf) : Map.<String, String>of();
        var members = new java.util.HashSet<>(stockInfoIndex.allCnCodes(asOf));

        for (var row : panel.rows().values()) {
            // 不信任旧面板成员/ST：按当前 asOf 成员集合交集过滤，ST 用当前 identity.name 判断
            if (!members.contains(row.code())) continue;
            var id = stockInfoIndex.getIdentity(row.code(), asOf);
            if (id == null) continue;
            if (policy.excludeBse() && row.bse()) continue;
            if (UniverseFilter.isStStock(id.name()) || !row.liquid()) continue;

            if (!policy.panelGate().test(row)) continue;

            var f = new EnumMap<Factor, Double>(Factor.class);
            f.putAll(row.factors());
            factorEngine.applyTransient(id, asOf, f,
                row.hasStockChg20() ? row.stockChg20() : Double.NaN,
                row.stockChg20Start(), asOf);
            var factors = StockFactors.of(f);
            if (factors.available() < 3) continue;
            gatePassed++;

            if (!policy.factorsPass().test(factors)) {
                countRejectReason(policy, factors);
                continue;
            }
            double custom = policy.score(factors);
            var ss = StockScore.fromFactors(row.code(), id.name(), industryOf(id, industryAsOf), factors);
            scored.add(new AbstractMap.SimpleEntry<>(ss, custom));
        }
        lastGatePassCount = gatePassed;

        List<Map.Entry<StockScore, Double>> ranked = scored;
        if (policy.applyIndustryNormalization()) {
            ranked = IndustryScoreNormalizer.normalize(scored,
                code -> sectorHeatService.getConceptTags(code, asOf));
        }
        ranked.sort(java.util.Comparator
            .comparingDouble((Map.Entry<StockScore, Double> e) -> e.getValue()).reversed()
            .thenComparing(e -> e.getKey().code()));
        return ranked;
    }

    // ═══════════════════════════════════════════════════════════════
    // Parallel factor computation
    // ═══════════════════════════════════════════════════════════════

    /**
     * 最近一次 computeAsOf 的「资产类别门禁之前」可用股票数。
     *
     * <p>用途: `ScoringSignalProvider` 用它判断"基本面覆盖度是否退化"——价值类门禁会把
     * 池子从 ~1000 收到 ~100，用**门禁后**的数量对比阈值必然误判为覆盖度崩了，
     * 白白回退到逐股串行（单轮回测 1min → 12min）。覆盖率要用门禁前的数看。
     */
    private volatile int lastGatePassCount;
    private final java.util.concurrent.atomic.AtomicInteger valueClassMissing =
        new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger valueClassOutOfRange =
        new java.util.concurrent.atomic.AtomicInteger();

    /** 最近一次批量评分中，通过质量门禁（class gate 之前）的股票数。 */
    public int lastGatePassCount() { return lastGatePassCount; }

    private List<Map.Entry<StockScore, Double>> computeFactorsParallel(
            List<String> codes, KLineStore.BatchResult klineBatch, LocalDate asOf,
            StrategyScoringPolicy policy, int publishLagDays) {
        var scored = new CopyOnWriteArrayList<Map.Entry<StockScore, Double>>();
        var fundCache = new ConcurrentHashMap<String, List<String>>();
        var skipped = new java.util.concurrent.atomic.AtomicInteger();
        var gatePassed = new java.util.concurrent.atomic.AtomicInteger();
        var industryAsOf = industryHistory != null
            ? industryHistory.snapshotAt(asOf) : Map.<String, String>of();
        int factorFail = 0;

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (String code : codes) {
                futures.add(executor.submit(() -> {
                    try {
                        var identity = stockInfoIndex.getIdentity(code, asOf);
                        if (identity == null) return;

                        // 检查缓存
                        var cached = FACTOR_CACHE.get(code, asOf, publishLagDays);
                        StockFactors factors;
                        if (cached.isPresent()) {
                            factors = cached.get();
                        } else {
                            var bars = klineBatch.forCode(code);
                            if (bars.isEmpty()) return;

                            // 预取基本面
                            var fundLines = fundCache.computeIfAbsent(code,
                                k -> finDataStore.queryHistory(k, asOf, publishLagDays, 16));

                            factors = factorEngine.compute(identity, asOf, bars, fundLines);
                            FACTOR_CACHE.put(code, asOf, publishLagDays, factors);
                        }
                        if (factors.available() < 3) return;
                        gatePassed.incrementAndGet();   // 资产类别门禁之前的可用数 = 数据覆盖度
                        // 资产类别门禁（价值池与回测同口径，避免评分榜 ≠ 可买清单）
                        if (!policy.factorsPass().test(factors)) {
                            countRejectReason(policy, factors);
                            return;
                        }

                        double custom = policy.score(factors);
                        var ss = StockScore.fromFactors(code, identity.name(),
                            industryOf(identity, industryAsOf), factors);
                        scored.add(new AbstractMap.SimpleEntry<>(ss, custom));
                    } catch (Exception e) {
                        // 坏股票跳过, 但必须可见 — DB 半路故障时静默产出残缺评分表当真实用
                        // 是回测/荐股的隐性数据质量事故（审计 F-20）
                        skipped.incrementAndGet();
                        LOG.debug("factor skipped for {}: {}", code, e.getMessage());
                    }
                }));
            }
            for (var f : futures) {
                try { f.get(); } catch (Exception e) { factorFail++; }
            }
        }

        lastGatePassCount = gatePassed.get();
        int skipN = skipped.get();
        LOG.info("BatchFactor: compute complete — {} scored, {} skipped, {} task-fail",
            scored.size(), skipN, factorFail);
        if (skipN * 20 > Math.max(1, codes.size())) {
            LOG.warn("BatchFactor: {} of {} stocks skipped — 评分表可能残缺，检查 DB/数据源后重跑",
                skipN, codes.size());
        }
        return new ArrayList<>(scored);
    }

    // ═══════════════════════════════════════════════════════════════
    // Helper methods
    // ═══════════════════════════════════════════════════════════════

    /** 门禁检查（简化版，使用批量数据）。
     * VALUE 不做规模门控 — 与 ValueStrategy.gatesPass 口径一致(宽候选池 ~1000 只)。 */
    private boolean qualityGateOk(StrategyScoringPolicy policy, String code,
                                   KLineStore.BatchResult batch, LocalDate asOf,
                                   int publishLagDays) {
        var fundLines = finDataStore.queryHistory(code, asOf, publishLagDays,
            policy.qualityGateHistoryQuarters());
        return policy.gatesPass().test(fundLines);
    }

    /** Optional strategy-declared reason for a failed factorGate; absent = no attribution. */
    private void countRejectReason(StrategyScoringPolicy policy, StockFactors factors) {
        var reasonFn = policy.valueClassRejectReason();
        if (reasonFn == null) return;
        var reason = reasonFn.apply(factors);
        if (reason != null && reason != GateRules.ValueClassReject.PASS
                && reason != GateRules.ValueClassReject.OFF) {
            countValueReject(reason);
        }
    }

    private String industryOf(StockIdentity id, Map<String, String> industryAsOf) {
        if (industryAsOf == null || id == null) return "";
        String historical = industryAsOf.get(id.code());
        return historical == null ? "" : historical;
    }
}
