package com.jujin.harness.market.collector;

import com.jujin.harness.market.store.IndexKlineStore;

import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.harness.market.store.KlineStore;

/**
 * 基准指数日线采集器 — 独立于个股采集链路。
 *
 * <p>源：腾讯 fqkline 指数接口（{@code day} 键，无复权）。落 {@link IndexKlineStore}。
 * 触发方式：启动 warmup + 定时任务增量维护（每次只补 latestDate 之后的数据）。
 */
public final class IndexKLineCollector {

    private static final Logger LOG = LoggerFactory.getLogger(IndexKLineCollector.class);

    /** 指数历史回补起点。 */
    public static final LocalDate HISTORY_SINCE = LocalDate.of(2020, 1, 1);

    private final TencentKLineClient tencentKLineClient;
    private final IndexKlineStore indexStore;

    @Inject
    public IndexKLineCollector(TencentKLineClient tencentKLineClient, IndexKlineStore indexStore) {
        this.tencentKLineClient = tencentKLineClient;
        this.indexStore = indexStore;
    }

    /** 增量采集默认基准清单：每码补齐到今日。返回总落库条数。 */
    public int collectAll() {
        return collect(IndexCode.DEFAULT_SET);
    }

    public int collect(List<String> prefixedCodes) {
        int total = 0;
        List<String> failed = new ArrayList<>();
        for (String code : prefixedCodes) {
            try {
                total += collectOne(code);
            } catch (Exception e) {
                LOG.warn("IndexKLineCollector: {} failed: {}", code, e.getMessage());
                failed.add(code);
            }
        }
        LOG.info("IndexKLineCollector: {} bars collected ({} ok, {} failed)",
            total, prefixedCodes.size() - failed.size(), failed.size());
        return total;
    }

    /** 单只指数：从 latestDate+1（或历史起点）补齐到今日。 */
    public int collectOne(String prefixedCode) {
        LocalDate from = indexStore.latestDate(prefixedCode).map(d -> d.plusDays(1))
            .orElse(HISTORY_SINCE);
        LocalDate to = LocalDate.now();
        if (!from.isBefore(to) && !from.equals(to)) return 0;
        var bars = tencentKLineClient.fetchIndex(prefixedCode, from, to);
        int upserted = indexStore.upsert(prefixedCode, bars);
        if (upserted > 0 || !bars.isEmpty()) {
            LOG.info("IndexKLineCollector: {} +{} bars (now {})", prefixedCode, upserted,
                indexStore.latestDate(prefixedCode).orElse(null));
        }
        return upserted;
    }
}