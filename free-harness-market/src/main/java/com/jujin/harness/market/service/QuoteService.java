package com.jujin.harness.market.service;

import com.jujin.harness.market.client.FundamentalsClient;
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
 */
public final class QuoteService {

    private static final Logger LOG = LoggerFactory.getLogger(QuoteService.class);

    private final TencentQuoteClient tencent;
    private final SinaQuoteClient sina;
    private final FundamentalsClient fundamentals;
    private final FundamentalsStore finData;

    @com.jujin.freeway.ioc.annotation.Inject
    public QuoteService(TencentQuoteClient tencent, SinaQuoteClient sina,
                        FundamentalsClient fundamentals, FundamentalsStore finData) {
        this.tencent = Objects.requireNonNull(tencent, "tencent");
        this.sina = Objects.requireNonNull(sina, "sina");
        this.fundamentals = Objects.requireNonNull(fundamentals, "fundamentals");
        this.finData = Objects.requireNonNull(finData, "finData");
    }

    public StockQuote snapshot(String code) throws IOException, InterruptedException {
        StockQuote q = null;
        if (!com.jujin.harness.kernel.CollectSettings.tencentDisabled()) {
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

    public Map<String, StockQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        Map<String, StockQuote> quotes;
        if (com.jujin.harness.kernel.CollectSettings.tencentDisabled()) {
            quotes = Map.of();   // 运维禁用：不尝试、不记样本（未服务 ≠ 成功）
        } else {
            long start = System.nanoTime();
            try {
                quotes = tencent.fetch(codes, Market.CN);
                com.jujin.harness.market.health.SourceHealth.record("tencent", "quote_batch", true,
                    (System.nanoTime() - start) / 1_000_000L, null);
            } catch (IOException | InterruptedException | RuntimeException e) {
                com.jujin.harness.market.health.SourceHealth.record("tencent", "quote_batch", false,
                    (System.nanoTime() - start) / 1_000_000L,
                    e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                throw e;
            }
        }
        // 不原地 replaceAll：fetch 在某些路径返回不可变 Map（空结果/只读包装）→ UOE
        var out = new java.util.LinkedHashMap<String, StockQuote>();
        for (var e : quotes.entrySet()) out.put(e.getKey(), enrichTtm(e.getValue()));
        return out;
    }

    /**
     * 本地补齐估值字段：PE-TTM（东财 TTM EPS，主源自带则尊重）与
     * PB（fin_data 最新 BPS——两个源都不带 PB 或 PB 缺失时兜底）。
     */
    private StockQuote enrichTtm(StockQuote q) {
        if (q == null || q.curPrice() == null || q.market() != Market.CN) return q;
        BigDecimal ttmEps = fundamentals.computeTtmEps(q.code());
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
