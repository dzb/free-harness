package com.jujin.harness.market.service;

import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基本面缓存刷新服务 — 检测并补充不完整的缓存。
 *
 * <p>在评分管道中调用，当某只股票的基本面记录 < 最低要求时，
 * 触发一次异步 API 采集。内置节流机制防止 API 过载。
 */
public final class FundamentalsRefreshService {

    private static final Logger LOG = LoggerFactory.getLogger(FundamentalsRefreshService.class);

    private final FundamentalsClient client;
    private final FundamentalsStore finDataStore;

    /** 最少需要的记录数。低于此值触发刷新。 */
    private static final int MIN_RECORDS = 12;

    /** 单次批跑最大刷新数。回填期临时提高。 */
    private static final int MAX_PER_BATCH = 500;

    /** 同一只股票两次刷新之间的最小间隔(秒)。 */
    private static final long COOLDOWN_SECONDS = 3600;

    private final AtomicInteger batchCount = new AtomicInteger(0);
    private final ConcurrentHashMap<String, Instant> lastRefresh = new ConcurrentHashMap<>();

    @Inject
    public FundamentalsRefreshService(FundamentalsClient client, FundamentalsStore finDataStore) {
        this.client = client;
        this.finDataStore = finDataStore;
    }

    /**
     * 如果某只股票的基本面数据不足，异步触发一次刷新。
     * 调用方无需等待结果——缓存会在下次查询时自然生效。
     */
    public void ensureFresh(String code) {
        // 节流检查 — compute 原子认领冷却窗（审计 F-30：旧 check-then-act 同码并发双刷，
        // 双份消耗东财限流配额）
        if (batchCount.get() >= MAX_PER_BATCH) return;
        var now = Instant.now();
        var claimed = lastRefresh.compute(code, (k, last) ->
            last != null && java.time.Duration.between(last, now).getSeconds() < COOLDOWN_SECONDS
                ? last : now);
        if (claimed != now) return; // 冷却未到期（或并发的另一路已认领）

        // 检查是否需要刷新
        int recordCount = finDataStore.count(code);
        boolean needsPublishDates = recordCount >= MIN_RECORDS
            && finDataStore.missingPublishDateCount(code) > 0;
        if (recordCount >= MIN_RECORDS && !needsPublishDates) return;
        LOG.info("Refreshing fundamentals: {} ({} records → need {})", code, recordCount, MIN_RECORDS);

        // 异步执行
        int current = batchCount.incrementAndGet();
        if (current > MAX_PER_BATCH) {
            batchCount.decrementAndGet();
            return;
        }
        Thread.ofVirtual().name("fund-refresh-" + code).start(() -> {
            try {
                if (needsPublishDates) {
                    var dates = client.fetchPublishDates(code);
                    finDataStore.patchPublishDates(code, dates);
                    return;
                }
                var stock = StockIdentity.of(code, Market.CN);
                var indicators = client.fetch(stock);
                if (!indicators.isEmpty()) {
                    finDataStore.append(code, indicators);
                    LOG.debug("Fundamentals refreshed: {} ({} records)", code, indicators.size());
                }
            } catch (IOException | InterruptedException e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                LOG.debug("Fundamentals refresh failed for {}: {}", code, e.getMessage());
            } catch (Exception e) {
                LOG.warn("Fundamentals refresh error for {}: {}", code, e.getMessage());
            } finally {
                batchCount.decrementAndGet();
            }
        });
    }

    /** 重置批跑计数器(新的批量评分开始时调用)。 */
    public void resetBatch() {
        batchCount.set(0);
    }
}
