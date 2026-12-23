package com.jujin.harness.market.service;

import com.jujin.harness.market.client.SinaQuoteClient;
import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 实时报价门面 — 腾讯主源 + 新浪回退 + 本地财报补齐 PE/PB。
 *
 * <p>2026-11-16 接线断裂修复：此前单链直连腾讯，腾讯限流（500ms 闸 + 熔断）
 * 即死路——云南白药诊断里 {@code get_quote} 直接"无报价数据"。现在：
 * <ol>
 *   <li>腾讯空返/熔断 → {@link SinaQuoteClient} 回退（无需 key，带 Referer）</li>
 *   <li>新浪报价无 PE/PB/股息率 → 本地补齐：PE-TTM = 价 ÷ TTM EPS（东财财报），
 *       PB = 价 ÷ 最新 BPS（fin_data）——任何源回来都是完整报价</li>
 * </ol>
 *
 * <p><b>批量链（2026-11-21）</b>：腾讯批量抛错/空返时不再整批失败，而是
 * ① 腾讯批量 → ② 新浪**真批量**（{@code hq.sinajs.cn/list=}，50 只/批）覆盖未命中 code →
 * ③ 仅对仍未命中的少量 code 走单码链路逐只兜底（有只数与时间预算）。
 * 每个报价带 {@code source}，上层据此标 degraded。
 */
public final class QuoteService {

    private static final Logger LOG = LoggerFactory.getLogger(QuoteService.class);

    /** 批量取数口（腾讯/新浪各自批量接口）。 */
    @FunctionalInterface
    interface BatchFn {
        Map<String, StockQuote> fetch(List<String> codes) throws Exception;
    }

    /** 单码取数口（生产 = 本类 {@link #snapshot}，含腾讯→新浪→本地补齐）。 */
    @FunctionalInterface
    interface SingleFn {
        StockQuote fetch(String code) throws Exception;
    }

    /** 逐码兜底最多再试多少只（批量两路都失败时）。 */
    static final int MAX_PER_CODE_FALLBACK = 10;
    /** 逐码兜底时间预算：每只有 1.5s 新浪闸 + 8s 超时，不设预算会拖穿工具 20s 上限。 */
    static final long PER_CODE_FALLBACK_BUDGET_MS = 8_000L;

    private final TencentQuoteClient tencent;
    private final SinaQuoteClient sina;
    private final BatchFn tencentBatch;
    private final BatchFn sinaBatch;
    private final SingleFn single;
    private final FundamentalsStore finData;

    @com.jujin.freeway.ioc.annotation.Inject
    public QuoteService(TencentQuoteClient tencent, SinaQuoteClient sina,
                        FundamentalsStore finData) {
        this(tencent, sina, tencent::fetch, sina::fetchBatch, null, finData);
    }

    private QuoteService(TencentQuoteClient tencent, SinaQuoteClient sina,
                         BatchFn tencentBatch, BatchFn sinaBatch, SingleFn single,
                         FundamentalsStore finData) {
        this.tencent = tencent;
        this.sina = sina;
        this.tencentBatch = Objects.requireNonNull(tencentBatch, "tencentBatch");
        this.sinaBatch = Objects.requireNonNull(sinaBatch, "sinaBatch");
        this.single = single != null ? single : this::snapshot;
        this.finData = finData;
    }

    /** 单测接缝：三路取数口注入，不触网、不需要财报库。 */
    static QuoteService forTests(BatchFn tencentBatch, BatchFn sinaBatch, SingleFn single) {
        return new QuoteService(null, null, tencentBatch, sinaBatch, single, null);
    }

    public StockQuote snapshot(String code) throws IOException, InterruptedException {
        StockQuote q = null;
        if (!com.jujin.harness.market.collect.CollectSettings.tencentDisabled()) {
            long start = System.nanoTime();
            try {
                q = tencent.fetchOne(StockIdentity.of(code, Market.CN));
                com.jujin.harness.market.health.SourceHealth.record("tencent", "quote", true,
                    (System.nanoTime() - start) / 1_000_000L, null);
            } catch (IOException e) {
                com.jujin.harness.market.health.SourceHealth.record("tencent", "quote", false,
                    (System.nanoTime() - start) / 1_000_000L, e.getMessage());
                LOG.debug("tencent quote failed for {}: {}", code, e.getMessage());
            }
        }
        if (q == null || q.curPrice() == null) {
            // 第二锚点：新浪实时行情（与 K 线第二锚点同源策略）
            long sinaStart = System.nanoTime();
            try {
                q = sina.fetchOne(code);
                com.jujin.harness.market.health.SourceHealth.record("sina", "quote", true,
                    (System.nanoTime() - sinaStart) / 1_000_000L, null);
            } catch (IOException e) {
                com.jujin.harness.market.health.SourceHealth.record("sina", "quote", false,
                    (System.nanoTime() - sinaStart) / 1_000_000L, e.getMessage());
                LOG.debug("sina quote fallback failed for {}: {}", code, e.getMessage());
            }
        }
        return enrichTtm(q);
    }

    /**
     * 批量报价（best-effort）：腾讯批量 → 新浪批量 → 逐码兜底（有限只数/预算）。
     *
     * <p>两路批量都失败时**不再整批抛错**——能拿到几只返回几只；调用方按每条的
     * {@code source} 判断降级（新浪服务 → 非首选源）。
     */
    public Map<String, StockQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        if (codes == null || codes.isEmpty()) return Map.of();
        var got = new java.util.LinkedHashMap<String, StockQuote>();

        // ① 腾讯批量（首选；运维禁用时不尝试、不记样本）
        if (!com.jujin.harness.market.collect.CollectSettings.tencentDisabled()) {
            long start = System.nanoTime();
            try {
                var batch = tencentBatch.fetch(codes);
                recordBatch("tencent", batch, start);
                putPriced(got, batch);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                recordBatchFail("tencent", start, e);
                LOG.debug("tencent quote_batch failed, falling back to sina: {}", e.getMessage());
            }
        }

        // ② 新浪真批量（未命中 code；一次数十只，走 1500ms 统一闸）
        var missing = codesWithout(codes, got);
        if (!missing.isEmpty()) {
            long start = System.nanoTime();
            try {
                var batch = sinaBatch.fetch(missing);
                recordBatch("sina", batch, start);
                putPriced(got, batch);
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                recordBatchFail("sina", start, e);
                LOG.debug("sina quote_batch failed, falling back to per-code: {}", e.getMessage());
            }
        }

        // ③ 逐码兜底（单码链路自带腾讯→新浪→本地补齐）；只数 + 时间双上限
        var still = codesWithout(codes, got);
        if (!still.isEmpty()) {
            long deadline = System.nanoTime() + PER_CODE_FALLBACK_BUDGET_MS * 1_000_000L;
            int attempted = 0;
            for (String code : still) {
                if (attempted >= MAX_PER_CODE_FALLBACK || System.nanoTime() > deadline) {
                    LOG.info("逐码报价兜底停止：已试 {} 只/上限 {}，超时={}；剩余 {} 只本轮未取到",
                        attempted, MAX_PER_CODE_FALLBACK, System.nanoTime() > deadline,
                        still.size() - attempted);
                    break;
                }
                attempted++;
                try {
                    var q = single.fetch(code);
                    if (hasPrice(q)) got.put(code, q);
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    LOG.debug("per-code quote fallback failed for {}: {}", code, e.getMessage());
                }
            }
        }

        // 按输入顺序输出，并本地补齐估值字段
        var out = new java.util.LinkedHashMap<String, StockQuote>();
        for (String code : codes) {
            var q = got.get(code);
            if (q != null) out.put(code, enrichTtm(q));
        }
        return out;
    }

    /** 批量结果记健康：空响应 ≠ 成功（被熔断/风控时腾讯正是空返）。 */
    private static void recordBatch(String source, Map<String, StockQuote> batch, long startNanos) {
        boolean served = batch != null && !batch.isEmpty();
        com.jujin.harness.market.health.SourceHealth.record(source, "quote_batch", served,
            (System.nanoTime() - startNanos) / 1_000_000L, served ? null : "empty response");
    }

    private static void recordBatchFail(String source, long startNanos, Exception e) {
        com.jujin.harness.market.health.SourceHealth.record(source, "quote_batch", false,
            (System.nanoTime() - startNanos) / 1_000_000L,
            e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
    }

    /** 只收有价格的；null/无价视为未命中，交给下一路。 */
    private static void putPriced(Map<String, StockQuote> into, Map<String, StockQuote> batch) {
        if (batch == null) return;
        for (var e : batch.entrySet()) {
            if (hasPrice(e.getValue())) into.put(e.getKey(), e.getValue());
        }
    }

    private static boolean hasPrice(StockQuote q) {
        return q != null && q.curPrice() != null;
    }

    /** 输入顺序去重后仍未命中的 code。 */
    private static List<String> codesWithout(List<String> codes, Map<String, StockQuote> got) {
        var out = new java.util.ArrayList<String>(codes.size());
        var seen = new java.util.HashSet<String>();
        for (String c : codes) {
            if (seen.add(c) && !got.containsKey(c)) out.add(c);
        }
        return out;
    }

    /**
     * 本地补齐估值字段：PE-TTM（本地 fin_data → 单季 → 滚动四季）与
     * PB（fin_data 最新 BPS——两个源都不带 PB 或 PB 缺失时兜底）。
     *
     * <p>2026-12-02：这里**不再**同步调东财 {@code computeTtmEps}。报价是首页
     * 高频接口，远端财报请求超时会把整批报价拖到 20s+；有本地财报就用本地，
     * 没有则保留主源自带的 PE(PETTM)。财报补数由后台 refresh 任务负责。
     */
    private StockQuote enrichTtm(StockQuote q) {
        if (q == null || q.curPrice() == null || q.market() != Market.CN) return q;
        if (finData == null) return q;   // 测试接缝：无财报库不补
        BigDecimal ttmEps = localTtmEps(q.code());
        BigDecimal peTtm = (ttmEps != null && ttmEps.signum() != 0)
            ? q.curPrice().divide(ttmEps, 2, RoundingMode.HALF_UP) : q.peTtm();
        BigDecimal pb = q.pb() != null ? q.pb() : localPb(q);
        if (peTtm == null && pb == null) return q;   // 无可补——原样返回
        return StockQuote.builder(StockIdentity.of(q.code(), q.market()))
            .name(q.name()).curPrice(q.curPrice()).lastClose(q.lastClose())
            .open(q.open()).high(q.high()).low(q.low())
            .volume(q.volume()).amount(q.amount())
            .pe(q.pe()).peTtm(peTtm).pb(pb)
            .marketCap(q.marketCap()).eps(q.eps()).dividendYield(q.dividendYield())
            .high52w(q.high52w()).low52w(q.low52w())
            .totalValue(q.totalValue()).circulateValue(q.circulateValue())
            .turnover(q.turnover()).highLimit(q.highLimit()).lowLimit(q.lowLimit())
            .changePct(q.changePct()).timestamp(q.timestamp()).source(q.source())
            .build();
    }

    /**
     * 本地财报 → TTM EPS：累计 EPS 先拆单季，再取最近连续四季求和。
     * 报告期升序（{@link FundamentalsStore#queryRows}）。缺任一季返回 null。
     */
    private BigDecimal localTtmEps(String code) {
        try {
            List<FinDataEntity> rows = finData.queryRows(code);
            if (rows.size() < 4) return null;
            var quarters = new java.util.ArrayList<BigDecimal>(rows.size());
            BigDecimal prevCum = null;
            int prevYear = -1;
            for (FinDataEntity r : rows) {
                if (r == null || r.reportDate() == null || r.eps() == null) {
                    quarters.add(null);
                    prevCum = null;
                    prevYear = -1;
                    continue;
                }
                int y = r.reportDate().getYear();
                BigDecimal single = (prevYear == y && prevCum != null)
                    ? r.eps().subtract(prevCum) : r.eps();
                quarters.add(single);
                prevCum = r.eps();
                prevYear = y;
            }
            if (quarters.size() < 4) return null;
            BigDecimal ttm = BigDecimal.ZERO;
            for (int i = quarters.size() - 4; i < quarters.size(); i++) {
                BigDecimal q = quarters.get(i);
                if (q == null) return null;
                ttm = ttm.add(q);
            }
            return ttm;
        } catch (Exception e) {
            LOG.debug("localTtmEps {} failed: {}", code, e.getMessage());
            return null;
        }
    }

    /** fin_data 最新一期 BPS → PB。财报缺失/非正返回 null（诚实降级）。 */
    private BigDecimal localPb(StockQuote q) {
        try {
            List<FinDataEntity> rows = finData.queryRows(q.code());
            for (int i = rows.size() - 1; i >= 0; i--) {
                BigDecimal bps = rows.get(i).bps();
                if (bps != null && bps.signum() > 0)
                    return q.curPrice().divide(bps, 2, RoundingMode.HALF_UP);
            }
        } catch (Exception e) {
            LOG.debug("localPb {} failed: {}", q.code(), e.getMessage());
        }
        return null;
    }
}
