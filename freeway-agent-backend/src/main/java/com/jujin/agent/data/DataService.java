package com.jujin.agent.data;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;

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
    private final StockNameIndex stockNameIndex;

    public DataService(@Inject KlineStore klineStore,
                       @Inject DataFeed dataFeed,
                       @Inject TencentQuoteClient quoteClient,
                       @Inject StockNameIndex stockNameIndex) {
        this.klineStore = klineStore;
        this.dataFeed = dataFeed;
        this.quoteClient = quoteClient;
        this.stockNameIndex = stockNameIndex;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 获取股票名称（从内存索引或实时查询）。 */
    public String getStockName(String code, Market market) {
        stockNameIndex.ensureLoaded();
        var entry = stockNameIndex.search(code, 1).stream()
            .filter(e -> e.code().equals(code))
            .findFirst();
        if (entry.isPresent()) return entry.get().name();
        try {
            var items = dataFeed.fetch(DataTopic.QUOTE, code, market);
            if (!items.isEmpty()) {
                String c = items.get(0).content();
                int idx = c.indexOf(" (");
                return idx > 0 ? c.substring(0, idx).strip() : code;
            }
        } catch (Exception e) {
            LOG.debug("Name fetch failed for {}: {}", code, e.getMessage());
        }
        return code;
    }

    /**
     * 获取 K 线数据。
     *
     * <p>本地 KlineStore 中有满足新鲜度要求的数据则直接返回；
     * 否则自动触发采集（通过 DataFeed/mootdx），持久化后再返回。
     *
     * @param code      股票代码
     * @param market    市场
     * @param period    周期（日/周/月）
     * @param minBars   最少需要的 K 线根数（用于确定查询时间范围）
     * @param freshness 可接受的数据新鲜度
     * @return K 线列表（至少 {@code minBars} 根，不足时有多少返多少）
     */
    public List<? extends KLineBar> getKLine(String code, Market market,
                                              KlineStore.Period period, int minBars,
                                              Freshness freshness) {
        LocalDate to = LocalDate.now();
        LocalDate from = to.minusDays(minBars + 10L); // 额外 buffer，避免边界截断
        var bars = klineStore.query(code, market, period, from, to);

        if (isFreshEnough(bars, freshness)) {
            return bars;
        }

        // 新鲜度不满足 → 尝试补充
        try {
            int fetched = fetchAndStoreKLine(code, market, period);
            if (fetched > 0) {
                bars = klineStore.query(code, market, period, from, to);
            }
        } catch (Exception e) {
            LOG.warn("Failed to refresh K-line for {}: {}", code, e.getMessage());
        }

        return bars;
    }

    /** 获取 K 线（默认日线 + 250 根 + 容忍 3 天）。 */
    public List<? extends KLineBar> getKLine(String code, Market market) {
        return getKLine(code, market, KlineStore.Period.DAILY, 250, Freshness.RECENT);
    }

    /**
     * 获取实时行情（含 PE/PB）。
     *
     * <p>行情数据始终实时查询，不读缓存。
     */
    public GlobalQuote getQuote(String code, Market market) {
        try {
            return quoteClient.fetchOne(code, market);
        } catch (Exception e) {
            LOG.warn("Quote fetch failed for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /**
     * 获取数据项（基本面、新闻、情绪等）。
     *
     * <p>非 K 线类数据走 DataFeed 适配器架构，自动使用 {@code FundamentalsCache}、
     * {@code NewsCache} 等本地缓存。
     *
     * @param topic     数据主题
     * @param code      股票代码
     * @param market    市场
     * @return 归一化的 DataItem（空 content 表示无数据）
     */
    public DataItem getData(DataTopic topic, String code, Market market) {
        try {
            return dataFeed.collect(topic, code, market);
        } catch (Exception e) {
            LOG.warn("Data fetch failed for {} topic={}: {}", code, topic, e.getMessage());
            return TopicNormalizer.normalize(topic, Collections.emptyList());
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
            try {
                var mootdx = new MootdxClient();
                var fetched = mootdx.kline(code, MootdxClient.Period.DAILY, 300);
                if (fetched != null && !fetched.isEmpty()) {
                    return klineStore.upsert(fetched, code, market, period);
                }
            } catch (Exception e) {
                LOG.warn("Mootdx K-line fetch failed for {}: {}", code, e.getMessage());
            }
        }
        // US/HK → DataFeed 适配器
        dataFeed.collect(DataTopic.KLINE, code, market);
        return 0;
    }
}
