package com.jujin.harness.strategy;

import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.indicator.AiguPrimitives;
import com.jujin.harness.market.indicator.CounterStrikeDetector;
import com.jujin.harness.market.indicator.VolumeProfileEngine;
import com.jujin.harness.market.indicator.VolumePriceClassifier;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.FundamentalsRefreshService;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 客观因子引擎 — 从本地缓存一次性算出 {@link StockFactors}(各因子 0-100 强度)。
 *
 * <p>三种投资哲学共享同一份因子;因子强度保持客观(越高=该因子越显著),
 * "好/坏"由哲学用符号决定。所有输入均来自现有数据层,无新增网络依赖。
 *
 * <p>强度归一化区间基于 A 股实际分布经验值:
 * <pre>
 *   PE:  [5, 40]   → 0-100  (越高越贵)
 *   PB:  [0.5, 5]  → 0-100  (越高越贵)
 *   PS:  [0.3, 5]  → 0-100  (越高越贵, 市销率偏低因营收基数大)
 *   ROE: [0, 40%]  → 0-100  (越高越好, 40%封顶=A股高ROE上限)
 *   毛利率: [0, 60%] → 0-100 (60%封顶=高毛利消费/医药)
 *   净利率: [0, 40%] → 0-100
 *   负债率: [0, 100%]→ 0-100 (越高杠杆越大)
 *   流动比: [0, 3]   → 0-100
 *   EPS增长: [-50%, +50%] → 0-100
 *   营收增长: 同上
 *   动量(半年收益): [-30%, +50%] → 0-100
 *   资金流: 近5日主力方向 → 0-100 (全流入=100, 全流出=0)
 *   股息率: [0, 5%] → 0-100 (越高分红越多)
 * </pre>
 *
 * <p>Freeway 约定: 构造函数 {@code @Inject}, 全部经 IoC 装配, 不手动 new。
 */
public final class FactorEngine {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(FactorEngine.class);

    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;
    private final FundamentalsRefreshService fundamentalsRefreshService;
    private final com.jujin.harness.market.store.CorporateEventStore corporateEventStore;
    /** 公司行动事件按股票缓存；短 TTL 兼顾逐股性能与事件更新后的可见性。 */
    private static final java.time.Duration DIVIDEND_CACHE_TTL = java.time.Duration.ofMinutes(5);
    private record CachedEvents(java.time.Instant loadedAt,
                                List<com.jujin.harness.market.store.CorporateEventStore.CorporateEvent> events) {}
    private final java.util.concurrent.ConcurrentHashMap<String, CachedEvents>
        dividendEventCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 逆击检测器 — 无状态纯算法，实例字段复用。 */
    private final CounterStrikeDetector counterStrikeDetector = new CounterStrikeDetector();
    /** 量能分布检测器 — 使突击型逆击在核心因子管道中可用。 */
    private final VolumeProfileEngine volumeProfileEngine = new VolumeProfileEngine();

    /** 兼容旧 6 参构造（无公司行动源时股息仍用代理）。 */
    public FactorEngine(KLineStore klineStore,
                        FundamentalsStore finDataStore,
                        FundFlowCache fundFlowCache,
                        NewsCache newsCache,
                        SectorHeatService sectorHeatService,
                        FundamentalsRefreshService fundamentalsRefreshService) {
        this(klineStore, finDataStore, fundFlowCache, newsCache, sectorHeatService,
            fundamentalsRefreshService, null);
    }

    @Inject
    public FactorEngine(KLineStore klineStore,
                        FundamentalsStore finDataStore,
                        FundFlowCache fundFlowCache,
                         NewsCache newsCache,
                         SectorHeatService sectorHeatService,
                         FundamentalsRefreshService fundamentalsRefreshService,
                         com.jujin.harness.market.store.CorporateEventStore corporateEventStore) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
        this.newsCache = newsCache;
        this.sectorHeatService = sectorHeatService;
        this.fundamentalsRefreshService = fundamentalsRefreshService;
        this.corporateEventStore = corporateEventStore;
    }

    /** 算某股票在 asOf 时点的全部客观因子强度。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf) {
        if (shouldRefreshFundamentals() && fundamentalsRefreshService != null) {
            fundamentalsRefreshService.ensureFresh(stock.code());
        }
        var fundLines = finDataStore.queryHistory(stock.code(), asOf, 90, 16);
        return computeWithData(stock, asOf, null, fundLines);
    }

    /** 回测期（BacktestContext.offline）禁止任何联网补数；纯函数便于回归。 */
    static boolean shouldRefreshFundamentals() {
        return !com.jujin.harness.backtest.engine.BacktestContext.offline();
    }

    /** 使用预取的基本面数据（回测加速：避免门禁+因子计算重复查库）。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf, List<String> preFetchedFundLines) {
        return computeWithData(stock, asOf, null, preFetchedFundLines);
    }

    /** 使用预取的 K 线和基本面数据，批量管道与顺序管道共用同一计算逻辑。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf,
                                List<? extends KLineBar> preFetchedBars,
                                List<String> preFetchedFundLines) {
        return computeWithData(stock, asOf, preFetchedBars, preFetchedFundLines);
    }

    private StockFactors computeWithData(StockIdentity stock, LocalDate asOf,
                                         List<? extends KLineBar> preFetchedBars,
                                         List<String> fundLines) {
        List<? extends KLineBar> bars = preFetchedBars != null
            ? preFetchedBars
            : klineStore.query(stock.code(), Market.CN, KLineStore.Period.DAILY,
                asOf.minusDays(400), asOf, KLineStore.ADJUST_QFQ, asOf); // V2: asOf 锚定 PIT QFQ

        Map<Factor, Double> f = computeStable(stock, asOf, bars, fundLines);
        double stockChg20 = bars != null && bars.size() >= 20
            ? momentumRaw20(bars) : Double.NaN;
        LocalDate windowStart = bars != null && !bars.isEmpty()
            ? bars.get(Math.max(0, bars.size() - 20)).date() : null;
        LocalDate windowEnd = bars != null && !bars.isEmpty()
            ? bars.get(bars.size() - 1).date() : null;
        applyTransient(stock, asOf, f, stockChg20, windowStart, windowEnd);
        return StockFactors.of(f);
    }

    /**
     * 稳定因子 — 只依赖 {@code (asOf, bars, fundLines)}，可写入因子面板跨策略复用。
     *
     * <p>不含 SENTIMENT / FLOW / SECTOR_HEAT / MOMENTUM_LEADERSHIP（瞬时因子，
     * 见 {@link #applyTransient}）。调用方负责传入截至 asOf 的前复权 K 线与
     * 按出版滞后截断的财报行。
     */
    Map<Factor, Double> computeStable(StockIdentity stock, LocalDate asOf,
                                      List<? extends KLineBar> bars,
                                      List<String> fundLines) {
        Map<Factor, Double> f = new EnumMap<>(Factor.class);
        List<String> lines = fundLines != null ? fundLines : List.of();

        // 艾古位置感知: 52周价格位置 0.0-1.0, 用于修正量价因子方向（外部作用域）
        double pricePos52w = 0.5;
        if (bars != null && !bars.isEmpty()) {
            double price = bars.get(bars.size() - 1).close().doubleValue();
            if (price > 0) {
                if (bars.size() >= 20) {
                    pricePos52w = com.jujin.harness.market.indicator.VolumePriceClassifier.calcPricePos52w(bars);
                }

                if (bars.size() >= 120) {
                    f.put(Factor.MOMENTUM, momentumIntensity(bars));
                    f.put(Factor.PRICE52W, price52wIntensity(bars));
                }
                if (bars.size() >= 20) {
                    f.put(Factor.VOLUME, volumeIntensity(bars));
                }
                // 量价背离: 价涨量缩=衰竭, 价跌量增=吸筹
                if (bars.size() >= 20) {
                    f.put(Factor.VOL_PRICE_DIV, volPriceDivergence(bars, pricePos52w));
                }

                // 艾古理论因子（复用同一批 bars）
                // 反者道之动: 动量极值→反转概率（需≥120根bars=momentum已算）
                if (bars.size() >= 120) {
                    double mom = momentumRaw(bars); // 复用动量原始值
                    f.put(Factor.REVERSAL, reversalIntensity(mom));
                }
                // 有效放量吸筹: 缩量收敛后放量突破（位置感知）
                if (bars.size() >= 60) {
                    f.put(Factor.ACCUMULATION, accumulationIntensity(bars, pricePos52w));
                }
                // 艾古逆击: 阻击/突击=正信号, 空头逆击(放量不涨)=负信号 (≥60根)
                computeCounterStrike(bars, f);
                // 路线图阶段: 250日结构分析（含缩量底预检查）
                if (bars.size() >= 250) {
                    f.put(Factor.ROADMAP, roadmapStage(bars, pricePos52w));
                }
                // 艾古框架基元: 获利盘 P + 上方套牢盘占比（与 AiguPrimitives 同源）
                if (bars.size() >= 60) {
                    f.putAll(aiguStructure(bars));
                }

                // 估值: TTM PE（复用 fundLines）
                // 负利润闸门: 最新季报亏损时不计算PE, 避免TTM聚合掩盖当前亏损
                boolean latestLossMaking = latestHasLoss(lines);
                Double ttmEps = ValuationScoreUtil.ttmEpsFromCacheLines(lines);
                if (!latestLossMaking && ttmEps != null && ttmEps > 0) {
                    f.put(Factor.PE, peIntensity(price / ttmEps));
                }

                // 基本面 + 成长 + 稳定性 + PS + 股息率（复用 fundLines）
                computeFundamentals(stock, asOf, lines, price, f);
            }
        }

        // 交互因子: TRUE_PROFIT = min(CASH_QUALITY, ROE)
        if (f.containsKey(Factor.CASH_QUALITY) && f.containsKey(Factor.ROE)) {
            f.put(Factor.TRUE_PROFIT, Math.min(f.get(Factor.CASH_QUALITY), f.get(Factor.ROE)));
        }
        return f;
    }

    /**
     * 瞬时因子 — 新闻/资金流/板块缓存与板块领导力。
     *
     * @param stockChg20 个股近 20 日收益；数据不足时传 {@link Double#NaN}
     */
    /**
     * 瞬时评分输入指纹（P1-C）：板块快照 + 分类历史 + news/fundflow 内容摘要 + taxonomy。
     * transientDataFingerprint 不含 taxonomy，供 provider 使用自身 SectorHeatService 实例的 taxonomy。
     */
    public String transientInputFingerprint(LocalDate asOf) {
        String taxonomy = sectorHeatService == null ? "none"
            : sectorHeatService.taxonomyFingerprint(asOf);
        String data = transientDataFingerprint(asOf);
        return shortSha("taxonomy=" + taxonomy + "|" + data);
    }

    /** 不含 taxonomy 的瞬时数据指纹：sectors 内容 + news/fundflow 目录内容摘要。 */
    public String transientDataFingerprint(LocalDate asOf) {
        String sectorFiles = sectorHeatService == null ? "none"
            : sectorHeatService.sectorFilesFingerprint();
        String newsSig = directorySignature(newsCache == null ? null : newsCache.directory());
        String flowSig = directorySignature(fundFlowCache == null ? null
            : fundFlowCache.directory());
        return shortSha("sectorFiles=" + sectorFiles + "|news=" + newsSig + "|flow=" + flowSig);
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, String> DIGEST_CACHE =
        new java.util.concurrent.ConcurrentHashMap<>();

    private static String shortSha(String material) {
        try {
            var d = java.security.MessageDigest.getInstance("SHA-256")
                .digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(material.hashCode());
        }
    }

    /**
     * 目录签名：递归文件按相对路径+size+mtime+内容 SHA-256（内容摘要有元数据/ctime 缓存，
     * 同一 size/mtime 覆盖在 Unix 上因 ctime 变化重算）。
     */
    private static String directorySignature(java.nio.file.Path dir) {
        if (dir == null) return "none";
        try {
            if (!java.nio.file.Files.isDirectory(dir)) return "missing";
            var entries = new java.util.ArrayList<String>();
            try (var walk = java.nio.file.Files.walk(dir)) {
                for (java.nio.file.Path p : walk.toList()) {
                    if (!java.nio.file.Files.isRegularFile(p)) continue;
                    String rel = dir.relativize(p).toString().replace('\\', '/');
                    long size = java.nio.file.Files.size(p);
                    String mtime = java.nio.file.Files.getLastModifiedTime(p).toInstant().toString();
                    entries.add(rel + "|" + size + "|" + mtime + "|" + contentDigest(p, size, mtime));
                }
            }
            java.util.Collections.sort(entries);
            return shortSha(String.join("\n", entries));
        } catch (Exception e) {
            return "error:" + e.getClass().getSimpleName() + ":"
                + Integer.toHexString(String.valueOf(e.getMessage()).hashCode());
        }
    }

    /** 文件内容 SHA-256；元数据(size+mtime+unix:ctime)不变时复用缓存，ctime 不可用则每次重算。 */
    static String contentDigest(java.nio.file.Path p, long size, String mtime) {
        String ctime = null;
        try {
            ctime = String.valueOf(java.nio.file.Files.getAttribute(p, "unix:ctime"));
        } catch (Exception ignored) { /* 非 Unix 或无 ctime：不缓存，保证正确性 */ }
        String key = ctime == null ? null : p.toAbsolutePath() + "|" + size + "|" + mtime + "|" + ctime;
        if (key != null) {
            String hit = DIGEST_CACHE.get(key);
            if (hit != null) return hit;
        }
        try {
            byte[] bytes = java.nio.file.Files.readAllBytes(p);
            var d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            var sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format("%02x", d[i]));
            String digest = sb.toString();
            if (key != null) {
                if (DIGEST_CACHE.size() >= 20000) DIGEST_CACHE.clear();
                DIGEST_CACHE.put(key, digest);
            }
            return digest;
        } catch (Exception e) {
            return "error:" + e.getClass().getSimpleName() + ":"
                + Integer.toHexString(String.valueOf(e.getMessage()).hashCode());
        }
    }

    /** 清空跨回测内存缓存（分红事件缓存等），下一次按需加载。 */
    public void resetRunCaches() {
        dividendEventCache.clear();
    }

    void applyTransient(StockIdentity stock, LocalDate asOf, Map<Factor, Double> f,
                        double stockChg20) {
        applyTransient(stock, asOf, f, stockChg20, null, null);
    }

    /**
     * @param windowStart 个股 20 日收益的起始交易日（与 stockChg20 同一窗口）
     * @param windowEnd   个股 20 日收益的结束交易日
     */
    void applyTransient(StockIdentity stock, LocalDate asOf, Map<Factor, Double> f,
                        double stockChg20, LocalDate windowStart, LocalDate windowEnd) {
        // 情绪
        double sent = ScoreUtils.scoreSentiment(newsCache.query(stock.code(), asOf));
        f.put(Factor.SENTIMENT, sent);

        // 资金流: 近5日主力方向
        computeFlow(stock.code(), asOf, f);

        // 板块热度
        var sectorHeat = sectorHeatService.getStockSectorHeatValue(stock.code(), asOf);
        if (sectorHeat.isPresent()) {
            // 以 50 为中性，保留板块下跌的负向信息，避免下跌板块退化为缺失值。
            // 板块日涨跌通常 ±3% 以内：×500 映射到 35–65，±10% 打满 0/100。
            f.put(Factor.SECTOR_HEAT,
                ScoreUtils.clamp(50 + sectorHeat.getAsDouble() * 500));
        }

        // 注: SECTOR_RS_ACCEL 因子已移除（无策略加权引用；价值侧展示经 SectorRSService 直接读取）。
        // MOMENTUM_CONFIRMED（动量×量能交互项）已移除（信息已被 MOMENTUM/VOLUME 各自权重覆盖）。

        // 板块领导力: 个股与板块使用同一 20 日窗口的累计收益；板块单日涨跌
        // 不能与个股 20 日收益相减（F4）。窗口不完整时留空，不伪造超额。
        if (!Double.isNaN(stockChg20) && windowStart != null && windowEnd != null) {
            var sectorWindow = sectorHeatService.getStockSectorReturnDetail(
                stock.code(), windowStart, windowEnd);
            if (sectorWindow.available()) {
                f.put(Factor.MOMENTUM_LEADERSHIP,
                    leadershipIntensity(stockChg20, sectorWindow.value()));
            } else if (LOG.isDebugEnabled()) {
                LOG.debug("Sector leadership missing for {}: {} ({}/{} days, missing={})",
                    stock.code(), sectorWindow.reason(), sectorWindow.validDays(),
                    sectorWindow.expectedDays(), sectorWindow.missingDays().size());
            }
        }
    }

    /** 板块领导力强度：同窗口个股超额收益 [-15%, +15%] → 0-100。 */
    static double leadershipIntensity(double stockChg, double sectorChg) {
        return ScoreUtils.clamp((stockChg - sectorChg + 0.15) / 0.30 * 100);
    }

    /**
     * 艾古逆击因子: 阻击/突击型逆击 → COUNTER_STRIKE 正信号;
     * 空头逆击(放量不涨的多头陷阱) → 强度反向。突击型(放量突破HVN)
     * 近似 SUPPLY_EXHAUST"缩量通过HVN空头已消耗"。
     */
    private void computeCounterStrike(List<? extends KLineBar> bars, Map<Factor, Double> f) {
        if (bars.size() < 60) return;
        try {
            var profile = volumeProfileEngine.build(bars);
            var strikes = counterStrikeDetector.detect(bars, profile);
            if (!strikes.hasActiveSignal()) return;
            var sig = strikes.latestSignal();
            if (sig.type() == CounterStrikeDetector.StrikeType.BEARISH) {
                f.put(Factor.COUNTER_STRIKE, 100 - sig.confidence()); // 多头陷阱 → 反向
            } else {
                f.put(Factor.COUNTER_STRIKE, sig.confidence());
            }
            if (sig.type() == CounterStrikeDetector.StrikeType.ASSAULTING) {
                f.put(Factor.SUPPLY_EXHAUST, sig.confidence());
            }
        } catch (Exception ignored) {
            // 逆击检测是辅助信号，失败不阻塞评分
        }
    }

    /**
     * 艾古框架基元因子 — 直接复用 {@link AiguPrimitives}，保证评分与买卖判定同源。
     *
     * <ul>
     *   <li>{@link Factor#CHIP_PROFIT} = P×100：获利盘越厚，越接近公理一
     *       "所有人获利 = 抛压最大"的极值；对底部反转策略（R2/R4/R8）是负面因子</li>
     *   <li>{@link Factor#OVERHEAD_PRESSURE} = 上方套牢盘占比×100：头顶 HVN 越重，
     *       突破需要吃掉的空头越多（路线侦察的量化）</li>
     * </ul>
     */
    static Map<Factor, Double> aiguStructure(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < 60) return Map.of();
        int last = bars.size() - 1;
        var out = new EnumMap<Factor, Double>(Factor.class);
        out.put(Factor.CHIP_PROFIT,
            ScoreUtils.clamp(AiguPrimitives.profitRatio(bars, last, 120, 40) * 100));
        // 近距离上方套牢压力（20% 价格带内按距离衰减）：O(250)、零对象分配。
        // 不用全量 overheadRatio —— 它与 P 完全互补，作为第二个因子会共线。
        out.put(Factor.OVERHEAD_PRESSURE,
            ScoreUtils.clamp(AiguPrimitives.overheadPressure(bars, last, 250, 0.20) * 100));
        return out;
    }

    // ═══════════════════════════════════════════════════
    // 基本面: PB/ROE/毛利/净利/负债/流动 + PS + 股息 + 成长 + 稳定性
    // ═══════════════════════════════════════════════════

    private void computeFundamentals(StockIdentity stock, LocalDate asOf,
                                      List<String> lines, double price,
                                      Map<Factor, Double> f) {
        if (lines.isEmpty()) return;

        var sorted = dedupAndSort(lines);
        if (sorted.isEmpty()) return;

        // 最新一期基本面快照；估值/分红用滚动十二个月（TTM），避免年报与季报切换时
        // 营收和 EPS 随报告期长度跳变（F1）。其他质量指标仍用最新报告。
        Fund latest = parseFund(sorted.get(sorted.size() - 1).getValue());
        Ttm ttm = ttmFund(sorted, latest);
        // 负净资产/微权益闸门: totalEquity<1亿 → ROE/PB等指标无意义
        boolean insolvent = latest != null
            && latest.totalEquity != null && latest.totalEquity < 1_0000_0000;
        if (latest != null) {

            if (latest.bps != null && latest.bps > 0) {
                f.put(Factor.PB, insolvent ? 0 : pbIntensity(price / latest.bps));
            }
            // ROE 可信度: netProfit≤0 时 API 数据可能异常(如亏损但报+1007% ROE)
            boolean roeTrusted = !insolvent && latest.roe != null
                && latest.netProfit != null && latest.netProfit > 0;
            f.put(Factor.ROE, roeTrusted ? pctIntensity(latest.roe, 40) : 0.0);
            if (latest.grossMargin != null) f.put(Factor.GROSS_MARGIN, insolvent ? 0 : pctIntensity(latest.grossMargin, 60));
            if (latest.netMargin != null) f.put(Factor.NET_MARGIN, insolvent ? 0 : pctIntensity(latest.netMargin, 40));
            if (latest.debtRatio != null) f.put(Factor.DEBT, insolvent ? 0 : pctIntensity(latest.debtRatio, 100));
            if (latest.currentRatio != null) f.put(Factor.CURRENT_RATIO, insolvent ? 0 : pctIntensity(latest.currentRatio, 3));

            // PS 市销率: 用 TTM 营收/TTM 净利/EPS 反推股本，避免季报营收未年化。
            if (!insolvent
                    && ttm.revenue() != null && ttm.revenue() > 0
                    && ttm.netProfit() != null && ttm.netProfit() > 0
                    && ttm.eps() != null && ttm.eps() > 0) {
                double shares = ttm.netProfit() / ttm.eps();
                double revenuePerShare = ttm.revenue() / shares;
                if (revenuePerShare > 0) {
                    double ps = price / revenuePerShare;
                    f.put(Factor.PS, psIntensity(ps));
                }
            }

            // 股息率：优先使用事件表中近十二个月的实际每股派息；没有事件记录时
            // 才回退「TTM EPS × 30%」代理。代理口径与年度窗口在注释/文档中标明。
            Double actualDividend = trailingDividend(stock, asOf);
            if (actualDividend != null && price > 0) {
                double yield = actualDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5));
            } else if (ttm.eps() != null && ttm.eps() > 0
                    && ttm.netProfit() != null && ttm.netProfit() > 0
                    && price > 0) {
                double estDividend = ttm.eps() * 0.30;
                double yield = estDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5)); // 5%=满分
            }
        }

        // 成长: 匹配同季 (mm-dd) 做 YoY
        if (insolvent) zeroOut(f, Factor.EPS_GROWTH, Factor.REV_GROWTH, Factor.STABILITY,
            Factor.REVENUE_SCALE, Factor.ASSET_SCALE,
            Factor.TRUE_PROFIT, Factor.CASH_QUALITY,
            Factor.ACCUMULATION, Factor.ROADMAP);
        else {
            var growth = computeGrowth(sorted, f);
            if (!growth.computed() && LOG.isDebugEnabled()) {
                LOG.debug("Growth factors unavailable for {}@{}: {}",
                    stock != null ? stock.code() : "?", asOf, growth.reason());
            }
            computeStability(sorted, f);

            // 规模因子 + 深度质量因子（12字段补全后新增）
            if (latest != null) {
                if (ttm.revenue() != null && ttm.revenue() > 0) {
                    f.put(Factor.REVENUE_SCALE, scaleIntensity(ttm.revenue()));
                }
                if (ttm.eps() != null && ttm.eps() > 0
                        && ttm.netProfit() != null && ttm.netProfit() > 0
                        && price > 0) {
                    // 市值规模 = (净利润/EPS 估算总股本) × 当日可用的前复权收盘价。
                    // 价格随日变化，避免把账面净资产当成市值暴露（R2）。
                    double shares = ttm.netProfit() / ttm.eps();
                    double marketCap = shares * price;
                    f.put(Factor.ASSET_SCALE, scaleIntensity(marketCap));
                }
                // 深度质量: 从 JSON 提取 balance sheet + cash flow 字段
                String latestJson = sorted.get(sorted.size() - 1).getValue();
                computeDeepQuality(latestJson, ttm.revenue(), ttm.netProfit(), ttm.eps(), f);
            }
        }
    }

    private static void zeroOut(Map<Factor, Double> f, Factor... factors) {
        for (var x : factors) f.put(x, 0.0);
    }

    /** 现金质量 / 资产周转率 / 权益乘数 / ROA（依赖 balance sheet + cash flow）。 */
    private void computeDeepQuality(String json, Double revenue, Double netProfit,
                                     Double eps, Map<Factor, Double> f) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            // 总资产 / 归母权益（优先 API 直接值，无则用 bps 推导）
            Double ta = dbl(o, "totalAssets");
            Double te = dbl(o, "totalEquity");
            // 每股经营现金流
            Double ocfs = dbl(o, "opCashFlowPerShare");

            // Equity multiplier = totalAssets / totalEquity  (higher = more leverage)
            if (ta != null && ta > 0 && te != null && te > 0) {
                double em = ta / te;
                f.put(Factor.EQUITY_MULTIPLIER, ScoreUtils.clamp((em - 1) / 9.0 * 100));
            }
            // Cash quality = opCashFlowPerShare / eps
            if (ocfs != null && eps != null && eps > 0) {
                double cq = ocfs / eps;
                f.put(Factor.CASH_QUALITY, ScoreUtils.clamp(cq * 100));
            }
            // 当前仍是个股营收同比代理，避免把净利润增速误标成行业景气。
            Double revenueYoy = dbl(o, "revenueYoy");
            if (revenueYoy != null) {
                f.put(Factor.SECTOR_EARNINGS,
                    pctIntensity(Math.max(revenueYoy, 0), 50));
            }
        } catch (Exception e) { LOG.debug("Sector earnings factor skipped: {}", e.toString()); }
    }

    // ═══════════════════════════════════════════════════
    // 资金流因子: 解析 FundFlowCache 近5日内容
    // ═══════════════════════════════════════════════════

    void computeFlow(String code, LocalDate asOf, Map<Factor, Double> f) {
        var lines = fundFlowCache.query(code, asOf);
        if (lines.isEmpty()) return;

        int inflow = 0, outflow = 0;
        for (int i = Math.max(0, lines.size() - 5); i < lines.size(); i++) {
            String content = lines.get(i);
            if (content == null) continue;
            if (content.contains("主力流入")) inflow++;
            else if (content.contains("主力流出")) outflow++;
        }

        int total = inflow + outflow;
        if (total == 0) return;

        // 全流入=100, 全流出=0, 中性=50
        double score = 50 + (inflow - outflow) * 50.0 / total;
        f.put(Factor.FLOW, ScoreUtils.clamp(score));
    }

    // ═══════════════════════════════════════════════════
    // 去重/排序/解析
    // ═══════════════════════════════════════════════════

    private static List<Map.Entry<LocalDate, String>> dedupAndSort(List<String> lines) {
        var map = new LinkedHashMap<LocalDate, String>();
        for (String line : lines) {
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                LocalDate d = LocalDate.parse(ds.substring(0, 10));
                map.put(d, line);
            } catch (Exception e) { LOG.debug("Fund-flow date line skipped: {}", e.toString()); }
        }
        return map.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .collect(Collectors.toList());
    }

    /** 成长因子的对比期/缺失原因，供日志和诊断读取。 */
    record GrowthDiagnostic(boolean computed, String reason,
                            LocalDate latestReport, LocalDate priorReport) {}

    GrowthDiagnostic growthDiagnostic(List<String> lines) {
        var sorted = dedupAndSort(lines);
        return computeGrowth(sorted, new EnumMap<>(Factor.class));
    }

    private GrowthDiagnostic computeGrowth(List<Map.Entry<LocalDate, String>> sorted,
                                Map<Factor, Double> f) {
        if (sorted.size() < 2) {
            return new GrowthDiagnostic(false, "不足两个报告期", null, null);
        }

        var latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.getKey().toString().substring(5, 10);
        Fund latestFund = parseFund(latest.getValue());
        if (latestFund == null) {
            return new GrowthDiagnostic(false, "最新报告无法解析", latest.getKey(), null);
        }

        for (int i = sorted.size() - 2; i >= 0; i--) {
            var cand = sorted.get(i);
            String cMmdd = cand.getKey().toString().substring(5, 10);
            int cYear = cand.getKey().getYear();
            // 只接受上一年的同一报告期；缺 2024Q1 时不能拿 2023Q1 冒充一年同比。
            if (cMmdd.equals(mmdd) && cYear == latest.getKey().getYear() - 1) {
                Fund yearAgo = parseFund(cand.getValue());
                if (yearAgo == null) {
                    return new GrowthDiagnostic(false, "上年同期无法解析",
                        latest.getKey(), cand.getKey());
                }
                if (latestFund.eps != null && yearAgo.eps != null && yearAgo.eps > 0) {
                    double growth = (latestFund.eps - yearAgo.eps) / yearAgo.eps;
                    f.put(Factor.EPS_GROWTH, pctIntensity(growth * 100, 50));
                }
                if (latestFund.revenue != null && yearAgo.revenue != null && yearAgo.revenue > 0) {
                    double growth = (latestFund.revenue - yearAgo.revenue) / yearAgo.revenue;
                    f.put(Factor.REV_GROWTH, pctIntensity(growth * 100, 50));
                }
                return new GrowthDiagnostic(true, "",
                    latest.getKey(), cand.getKey());
            }
        }
        return new GrowthDiagnostic(false, "缺少上年同一报告期",
            latest.getKey(), null);
    }

    private void computeStability(List<Map.Entry<LocalDate, String>> sorted,
                                   Map<Factor, Double> f) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = parseFund(e.getValue());
            if (fu != null && fu.roe != null) roes.add(fu.roe);
        }
        if (roes.size() >= 3) {
            double mean = roes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = roes.stream().mapToDouble(r -> (r - mean) * (r - mean)).average().orElse(0);
            double std = Math.sqrt(var);
            f.put(Factor.STABILITY, ScoreUtils.clamp((20 - std) / 20 * 100));
        }
    }

    // ═══════════════════════════════════════════════════
    // 强度归一化 (0-100, 越高=因子越显著)
    // ═══════════════════════════════════════════════════

    /** PE 强度: [5,40] → 0-100。5 以下极便宜(0),40 以上极贵(100)。 */
    /** 微权益/资不抵债: totalEquity<1亿 → PE 无意义。 */
    static boolean latestHasLoss(List<String> lines) {
        if (lines == null || lines.isEmpty()) return false;
        var sorted = dedupAndSort(lines);
        if (sorted.isEmpty()) return false;
        Fund f = parseFund(sorted.get(sorted.size() - 1).getValue());
        return f != null && f.netProfit != null && f.netProfit < 0;
    }

    private static double peIntensity(double pe) {
        return ScoreUtils.clamp((pe - 5) / (40 - 5) * 100);
    }

    /** PB 强度: [0.5,5] → 0-100。0.5 以下破净(0),5 以上极贵(100)。 */
    private static double pbIntensity(double pb) {
        return ScoreUtils.clamp((pb - 0.5) / (5 - 0.5) * 100);
    }

    /** PS 强度: [0.3,5] → 0-100。0.3 以下极便宜,5 以上极贵。 */
    private static double psIntensity(double ps) {
        return ScoreUtils.clamp((ps - 0.3) / (5 - 0.3) * 100);
    }

    /**
     * 百分比强度归一化。full 为该指标的经验上限,full 以上=100。
     * <pre>
     *   ROE full=40        A股 ROE 实际分布多在 [0,25], 40 为高ROE上限
     *   毛利率 full=60      毛利率分布宽, 60%+ 属高毛利消费/医药
     *   净利率 full=40      40%+ 属极优质
     *   负债率 full=100     100% 杠杆上限
     *   流动比 full=3       3倍流动比已很安全
     *   增速 full=50        50% YoY增速上限(超出即满分)
     *   股息率 full=5       5%=满分(年化5%已很高)
     * </pre>
     */
    private static double pctIntensity(Double pct, double full) {
        if (pct == null) return Factor.NEUTRAL;
        return ScoreUtils.clamp(pct / full * 100);
    }

    /** 动量强度: 约半年(120根日K)收益, [-30%,+50%] → 0-100。调用前已确认 bars≥120。 */
    private static double momentumIntensity(List<? extends KLineBar> bars) {
        double ret = momentumRaw(bars);
        return ScoreUtils.clamp((ret + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 52周价位强度: 0=52周最低,100=52周最高。 */
    private static double price52wIntensity(List<? extends KLineBar> bars) {
        int n = Math.min(bars.size(), 250);
        double last = bars.get(bars.size() - 1).close().doubleValue();
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 50;
        return ScoreUtils.clamp((last - lo) / (hi - lo) * 100);
    }

    /**
     * 量能强度: 今日成交/20日均量, [0.5,2] → 0-100。
     * <p>保持客观中性: 放量=高分, 缩量=低分。
     * 策略通过自身权重决定如何解读（Momentum喜欢放量, VALUE通过逆击/供应消耗等因子实现位置感知）。
     */
    private static double volumeIntensity(List<? extends KLineBar> bars) {
        int n = bars.size();
        double today = bars.get(n - 1).volume();
        double sum = 0;
        for (int i = n - 20; i < n; i++) sum += bars.get(i).volume();
        double avg = sum / 20;
        if (avg <= 0) return Factor.NEUTRAL;
        return ScoreUtils.clamp((today / avg - 0.5) / (2 - 0.5) * 100);
    }

    /**
     * 量价背离强度 (0-100): 价量同向→0, 价量反向→100。
     *
     * <p>20日价格变化率 vs 近5日/20日均量变化率之差 × 150, clamp [0,100]。
     * 价涨量缩 = 衰竭信号, 价跌量增 = 吸筹信号 — 都是高背离强度。
     *
     * <p>艾古位置感知修正:
     * <ul>
     *   <li>极端高位(>0.85)缩量上涨 = 兑卦(虚中之实), 抛压极轻→不视为负面背离</li>
     *   <li>低位(<0.30)价涨量缩 = 真正的衰竭背离</li>
     * </ul>
     */
    private static double volPriceDivergence(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double pNow = bars.get(n - 1).close().doubleValue();
        double pPast = bars.get(n - 20).close().doubleValue();
        if (pPast <= 0) return Factor.NEUTRAL;
        double pChg = (pNow - pPast) / pPast;

        double vSum5 = 0, vSum20 = 0;
        for (int i = n - 5; i < n; i++) vSum5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vSum20 += bars.get(i).volume();
        double vAvg5 = vSum5 / 5;
        double vAvg20 = vSum20 / 20;
        if (vAvg20 <= 0) return Factor.NEUTRAL;
        double vChg = (vAvg5 - vAvg20) / vAvg20;

        // 背离 = 价变化率 − 量变化率; 同向→0, 反向→非零
        double div = pChg - vChg;

        // 艾古修正: 极端高位缩量上涨 ≠ 背离(兑卦虚中之实), 降低背离强度
        if (pricePos52w > 0.85 && pChg > 0 && vChg < 0) {
            // 高位+价涨+量缩: 兑卦, 抛压轻, 背离强度减半
            return ScoreUtils.clamp(Math.abs(div) * 75);
        }

        return ScoreUtils.clamp(Math.abs(div) * 150);
    }

    // ═══════════════════════════════════════════════════
    // 艾古理论因子
    // ═══════════════════════════════════════════════════

    /** 原始动量(约半年收益%)。 */
    private static double momentumRaw(List<? extends KLineBar> bars) {
        double now = bars.get(bars.size() - 1).close().doubleValue();
        double past = bars.get(bars.size() - 120).close().doubleValue();
        if (past <= 0) return 0;
        return now / past - 1;
    }

    /** 20日动量(短期趋势)。 */
    static double momentumRaw20(List<? extends KLineBar> bars) {
        int n = bars.size();
        double now = bars.get(n - 1).close().doubleValue();
        double past = bars.get(Math.max(0, n - 20)).close().doubleValue();
        return past > 0 ? now / past - 1 : 0;
    }

    /** 反者道之动: |动量| 越大, 趋势确认→反转概率越高。0=无反转信号, 100=极值待反转。 */
    private static double reversalIntensity(double momRaw) {
        double absMom = Math.abs(momRaw);  // 0% ~ 50%+
        // 涨幅绝对值越大→越极端→反转概率越高
        return ScoreUtils.clamp(absMom / 0.50 * 100);
    }

    /**
     * 有效放量吸筹: 缩量窄幅整理 → 突然放量突破（公理四：只看量价证据，不猜"庄"）。
     * <p>得分 = 振幅收敛分(40) + 量能突破分(40) + 方向分(20).
     *
     * <p>艾古位置感知修正:
     * <ul>
     *   <li>低位缩量盘整 = 筑底(加分)</li>
     *   <li>高位缩量盘整 = 暗渡陈仓出货(减分)</li>
     * </ul>
     */
    private static double accumulationIntensity(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double todayVol = bars.get(n - 1).volume();
        double todayClose = bars.get(n - 1).close().doubleValue();
        double yesterdayClose = bars.get(n - 2).close().doubleValue();

        // 振幅收敛: 近5日振幅 / 近20日振幅
        double range5 = 0, range20 = 0;
        double hi5 = 0, lo5 = Double.MAX_VALUE, hi20 = 0, lo20 = Double.MAX_VALUE;
        for (int i = n - 5; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi5) hi5 = h; if (l < lo5) lo5 = l;
        }
        for (int i = n - 20; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi20) hi20 = h; if (l < lo20) lo20 = l;
        }
        range5 = hi5 > 0 ? (hi5 - lo5) / lo5 : 1;
        range20 = hi20 > 0 ? (hi20 - lo20) / lo20 : 1;
        double contraction = range20 > 0 ? 1 - range5 / range20 : 0;

        // 量能突破: 今日量 / 5日均量
        double volSum5 = 0;
        for (int i = n - 5; i < n; i++) volSum5 += bars.get(i).volume();
        double avgVol5 = volSum5 / 5;
        double volRatio = avgVol5 > 0 ? todayVol / avgVol5 : 1;

        // 方向
        double dir = yesterdayClose > 0 ? (todayClose - yesterdayClose) / yesterdayClose : 0;

        double score = ScoreUtils.clamp(contraction * 40)       // 振幅收敛 (0-40)
                     + ScoreUtils.clamp((volRatio - 1) * 20)     // 量能突破 (0-40)
                     + (dir > 0 ? 20 : dir > -0.01 ? 10 : 0);  // 方向 (0-20)

        // 艾古位置修正: 缩量盘整场景
        boolean isShrink = volRatio < 0.8;
        if (isShrink) {
            if (pricePos52w < 0.30) {
                // 低位缩量盘整 = 筑底, 加分
                score += 15;
            } else if (pricePos52w > 0.70) {
                // 高位缩量盘整 = 暗渡陈仓出货, 减分
                score -= 20;
            }
        }

        return ScoreUtils.clamp(score);
    }

    /**
     * 路线图阶段: 分类股票在吸筹/试盘/洗盘/主升/出货五阶段中的位置。
     * <p>返回阶段分数: 0=出货/混沌, 20=吸筹, 40=试盘, 60=洗盘回踩, 80=主升浪。
     *
     * <p>顺序即优先级: 出货(极高位+巨量)先于主升判定 — 主升条件是出货条件的子集,
     * 放后则出货分支永不可达。
     *
     * <p>艾古缩量底预检查修正:
     * 低位缩量(吸筹)之前必须经过充分放量下跌(恐慌释放),
     * 否则缩量可能是下跌中继而非筑底。
     */
    static double roadmapStage(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double close = bars.get(n - 1).close().doubleValue();
        double close60d = bars.get(Math.max(0, n - 60)).close().doubleValue();

        // 250日高低
        double hi250 = 0, lo250 = Double.MAX_VALUE;
        for (int i = Math.max(0, n - 250); i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi250) hi250 = h; if (l < lo250) lo250 = l;
        }
        double range250 = hi250 - lo250;
        double position = range250 > 0 ? (close - lo250) / range250 : 0.5;

        // 20日 vs 60日均量
        double vol20 = 0, vol60 = 0;
        for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
        for (int i = Math.max(0, n - 60); i < n; i++) vol60 += bars.get(i).volume();
        vol20 /= 20; vol60 /= Math.min(60, n);
        double volRatio = vol60 > 0 ? vol20 / vol60 : 1;

        // 60日涨跌
        double trend60d = close60d > 0 ? (close - close60d) / close60d : 0;

        // 吸筹预检查: 缩量底之前是否有充分放量下跌?
        boolean priorPanicSell = false;
        int checkStart = Math.max(0, n - 80);
        int checkEnd = Math.max(0, n - 20);
        if (checkEnd > checkStart && position < 0.30) {
            // 计算检查窗口(当前60日窗口之前)的日均量
            double avgVol = 0;
            for (int i = checkStart; i < checkEnd; i++) avgVol += bars.get(i).volume();
            avgVol /= (checkEnd - checkStart);
            // 检查是否有>1.2倍均量的阴线(放量下跌,放宽阈值避免漏判底部)
            for (int i = checkStart; i < checkEnd; i++) {
                if (bars.get(i).volume() > avgVol * 1.2
                        && bars.get(i).close().compareTo(bars.get(i).open()) < 0) {
                    priorPanicSell = true;
                    break;
                }
            }
        }

        // 分类(顺序即优先级: 出货在前, 主升条件是其子集, 放后则出货永不可达)
        if (position > 0.90 && volRatio > 1.5) {
            return 0;   // 出货: 极高位+巨量
        }
        if (position > 0.85 && volRatio > 1.2 && trend60d > 0.1) {
            return 80;  // 主升浪: 高位+放量+上涨
        }
        if (position > 0.70 && volRatio > 0.8 && trend60d < 0.05 && trend60d > -0.10) {
            return 60;  // 洗盘回踩: 中高位+量不萎缩太多+不涨不跌
        }
        if (position > 0.30 && volRatio > 1.0 && trend60d > 0.05) {
            return 40;  // 试盘拉升: 中位+放量+上涨
        }
        // 吸筹: 低位+缩量, 但需要验证缩量前经过充分放量下跌
        if (position < 0.30 && volRatio < 0.9) {
            if (priorPanicSell) {
                return 20;  // 真吸筹: 缩量前有恐慌释放
            } else {
                return 10;  // 可能是下跌中继: 缩量前无充分放量下跌
            }
        }
        return 10;  // 混沌/过渡
    }

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    /** 测试/事件导入后主动失效分红事件缓存。 */
    void invalidateDividendCache() {
        dividendEventCache.clear();
    }

    /**
     * 近十二个月实际每股现金分红；null = 没有可用事件源，调用方回退代理。
     * 有事件记录但窗口内为 0 时返回 0（真实“无分红”），不再用 EPS 代理。
     */
    private Double trailingDividend(StockIdentity stock, LocalDate asOf) {
        if (corporateEventStore == null || stock == null || asOf == null) return null;
        try {
            String key = stock.market() + ":" + stock.code();
            var cached = dividendEventCache.get(key);
            var now = java.time.Instant.now();
            List<com.jujin.harness.market.store.CorporateEventStore.CorporateEvent> events;
            if (cached != null && cached.loadedAt().plus(DIVIDEND_CACHE_TTL).isAfter(now)) {
                events = cached.events();
            } else {
                events = corporateEventStore.events(stock.code(), stock.market());
                dividendEventCache.put(key, new CachedEvents(now, events));
            }
            if (events.isEmpty()) return null;
            LocalDate from = asOf.minusYears(1);
            double sum = 0;
            for (var e : events) {
                if (e.exDate().isAfter(from) && !e.exDate().isAfter(asOf)) {
                    sum += e.dividendPerShare().doubleValue();
                }
            }
            return sum;
        } catch (Exception e) {
            LOG.debug("Dividend events unavailable for {}: {}", stock.code(), e.getMessage());
            return null;
        }
    }

    /** 滚动十二个月估值基数；季度报告为累计口径时用“本期 + 上年年报 − 上年同期”。 */
    private record Ttm(Double revenue, Double netProfit, Double eps) {}

    private static Ttm ttmFund(List<Map.Entry<LocalDate, String>> sorted, Fund latest) {
        if (latest == null || sorted.isEmpty()) return new Ttm(null, null, null);
        var latestDate = sorted.get(sorted.size() - 1).getKey();
        if (latestDate.getMonthValue() == 12) {
            return new Ttm(latest.revenue, latest.netProfit, latest.eps);
        }
        Fund priorAnnual = findFund(sorted, LocalDate.of(latestDate.getYear() - 1, 12, 31));
        Fund priorSame = findFund(sorted, latestDate.minusYears(1));
        return new Ttm(
            ttmMetric(latest.revenue,
                priorAnnual != null ? priorAnnual.revenue : null,
                priorSame != null ? priorSame.revenue : null, latestDate),
            ttmMetric(latest.netProfit,
                priorAnnual != null ? priorAnnual.netProfit : null,
                priorSame != null ? priorSame.netProfit : null, latestDate),
            ttmMetric(latest.eps,
                priorAnnual != null ? priorAnnual.eps : null,
                priorSame != null ? priorSame.eps : null, latestDate));
    }

    private static Double ttmMetric(Double latest, Double priorAnnual, Double priorSame,
                                    LocalDate reportDate) {
        if (latest == null) return null;
        if (priorAnnual != null && priorSame != null) {
            return latest + priorAnnual - priorSame;
        }
        // 缺上年年报或同期：按累计报告期年化（3/6/9 个月 → 12 个月）。
        int month = reportDate.getMonthValue();
        if (month <= 0 || month > 12) return null;
        return latest * 12.0 / month;
    }

    private static Fund findFund(List<Map.Entry<LocalDate, String>> sorted, LocalDate date) {
        for (int i = sorted.size() - 1; i >= 0; i--) {
            if (sorted.get(i).getKey().equals(date)) {
                return parseFund(sorted.get(i).getValue());
            }
        }
        return null;
    }

    private record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity) {}

    private static Fund parseFund(String json) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            Double roe = dbl(o, "roe");
            Double eps = dbl(o, "eps");
            Double bps = dbl(o, "bps");
            Double grossMargin = dbl(o, "grossMargin");
            Double netMargin = dbl(o, "netMargin");
            Double debtRatio = dbl(o, "debtRatio");
            Double currentRatio = dbl(o, "currentRatio");
            Double revenue = dbl(o, "revenue");
            Double netProfit = dbl(o, "netProfit");
            Double totalEquity = dbl(o, "totalEquity");

            // 旧回填数据缺 bps/grossMargin/netMargin/debtRatio/currentRatio。
            // 不加推导 — 缺失=中性50，引入推导噪声比中性更危险。

            return new Fund(roe, eps, bps, grossMargin, netMargin,
                debtRatio, currentRatio, revenue, netProfit, totalEquity);
        } catch (Exception e) { return null; }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** 规模强度: log10 归一化, [10M=0, 1T=100]。 */
    private static double scaleIntensity(double amount) {
        // 10M=7, 100M=8, 1B=9, 10B=10, 100B=11, 1T=12
        double log10 = Math.log10(Math.max(amount, 1e7));
        return ScoreUtils.clamp((log10 - 7) / 5 * 100);
    }

}
