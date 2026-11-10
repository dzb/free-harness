package com.jujin.harness.market.service;
import com.jujin.harness.market.collector.DataCollector;

import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.market.Freshness;
import com.jujin.harness.market.GlobalQuote;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 统一数据服务 — 消费端只需声明需要什么数据，数据层负责本地检索、过期判断、自动补充和持久化。
 *
 * <p>每个 getter 方法遵循相同的 read-through cache 模式：
 * <ol>
 *   <li>查本地存储
 *   <li>判断数据新鲜度是否满足 {@link Freshness} 要求
 *   <li>满足 → 直接返回
 *   <li>不满足 → 从外部数据源采集 → 持久化 → 返回最新数据
 * </ol>
 *
 * <p>数据层内部实现细节对消费端完全不透明。
 */
public final class DataService {

    private static final Logger LOG = LoggerFactory.getLogger(DataService.class);

    private final KlineStore klineStore;
    private final DataFeed dataFeed;
    private final TencentQuoteClient quoteClient;
    private final com.jujin.harness.market.collector.DataCollector collector;
    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;

    public DataService(@Inject KlineStore klineStore,
                       @Inject DataFeed dataFeed,
                       @Inject TencentQuoteClient quoteClient,
                       @Inject com.jujin.harness.market.collector.DataCollector collector,
                       @Inject StockInfoIndex stockInfoIndex,
                       @Inject StockInfoEnricher stockInfoEnricher) {
        this.klineStore = klineStore;
        this.dataFeed = dataFeed;
        this.quoteClient = quoteClient;
        this.collector = collector;
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API — 统一使用 StockIdentity
    // ═══════════════════════════════════════════════════════════════

    /** 从目录解析 StockIdentity（补全名称）。 */
    public StockIdentity resolveIdentity(String code, Market market) {
        var id = stockInfoIndex.getIdentity(code);
        return id != null ? id : StockIdentity.of(code, market);
    }

    /** 获取股票名称 — StockIdentity.name() 通常已就绪。 */
    public String getStockName(StockIdentity stock) {
        return stock.name();
    }

    /**
     * 获取股票完整参考信息 — 组装 StockInfoIndex（核心字段）+ StockInfoEnricher（行业/概念）。
     *
     * <p>核心字段（exchange/board/area）始终填充。行业/概念来自缓存，
     * 未富化时为 null/空列表。需要确保富化时调用 {@link #enrichStockInfo}。
     */
    public StockInfo getStockInfo(StockIdentity stock) {
        var core = stockInfoIndex.getCore(stock);
        if (core == null) return null;
        var cached = stockInfoEnricher.peekCache(stock.code());
        if (cached != null && !cached.industry().isBlank()) {
            return core.enrich(cached.industry(), cached.conceptTags());
        }
        return core;
    }

    /**
     * 获取富化后的 StockInfo（含行业和概念标签）。
     * 读取缓存/持久化数据；在线来源已废（Fuyao 404），未命中返回核心字段。
     */
    public StockInfo enrichStockInfo(StockIdentity stock) {
        var core = stockInfoIndex.getCore(stock);
        if (core == null) return null;
        var entry = stockInfoEnricher.enrich(stock);
        return core.enrich(entry.industry(), entry.conceptTags());
    }

    /** 获取 K 线（默认日线 + 250 根 + 容忍 3 天）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock) {
        return getKLine(stock, KlineStore.Period.DAILY, 250, Freshness.RECENT);
    }

    /** 获取 K 线数据（完整参数）。 */
    public List<? extends KLineBar> getKLine(StockIdentity stock,
                                              KlineStore.Period period, int minBars,
                                              Freshness freshness) {
        LocalDate to = LocalDate.now();
        LocalDate from = to.minusDays(minBars + 10L);
        var code = stock.code(); var market = stock.market();
        var bars = klineStore.query(code, market, period, from, to, KlineStore.ADJUST_QFQ); // V2

        if (isFreshEnough(bars, freshness)) return bars;

        try {
            int fetched = fetchAndStoreKLine(code, market, period);
            if (fetched > 0)
                bars = klineStore.query(code, market, period, from, to, KlineStore.ADJUST_QFQ); // V2
        } catch (Exception e) {
            LOG.warn("Failed to refresh K-line for {}: {}", code, e.getMessage());
        }
        return bars;
    }

    /** 获取实时行情（含 PE/PB）。 */
    public GlobalQuote getQuote(StockIdentity stock) {
        try {
            return quoteClient.fetchOne(stock);
        } catch (Exception e) {
            LOG.warn("Quote fetch failed for {}: {}", stock.code(), e.getMessage());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部方法
    // ═══════════════════════════════════════════════════════════════

    /** 判断 K 线数据新鲜度是否满足要求。 */
    private static boolean isFreshEnough(List<? extends KLineBar> bars, Freshness freshness) {
        if (bars == null || bars.isEmpty()) return false;
        if (freshness == Freshness.REALTIME) return false; // K 线不支持实时
        if (freshness == Freshness.ANY) return true;
        LocalDate latest = bars.get(bars.size() - 1).date();
        if (latest == null) return false;
        return ChronoUnit.DAYS.between(latest, LocalDate.now()) <= freshness.maxDays();
    }

    /** 从外部采集 K 线并持久化，返回新增条数。 */
    private int fetchAndStoreKLine(String code, Market market, KlineStore.Period period) {
        if (market == Market.CN && period == KlineStore.Period.DAILY) {
            // 审计 2.3：CN 日线唯一写入方 = DataCollector（V2 raw+因子、NONE 基准、
            // 含 QFQ→raw 原子切换与账本维护）。旧实现直写 qfq 全史并以 QFQ 标签
            // upsert — 把 NONE 存量就地改标，账本"新鲜"而明细混口径，读取侧全乱。
            // 采集在跑时 collectOne 快速失败 → 回退存量陈旧数据（read-through 本就是尽力而为）。
            try {
                return collector.collectOne(code);
            } catch (Exception e) {
                LOG.debug("CN read-through collect skipped for {}: {}", code, e.getMessage());
                return 0;
            }
        }
        // DataFeed 适配器（只服务 A 股）
        dataFeed.collect(DataTopic.KLINE_DAILY, code, market);
        return 0;
    }
}
