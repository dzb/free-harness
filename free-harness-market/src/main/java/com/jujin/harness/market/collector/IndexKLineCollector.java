package com.jujin.harness.market.collector;

import com.jujin.harness.market.store.IndexKLineStore;

import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基准指数日线采集器 — 独立于个股采集链路。
 *
 * <p>源：腾讯 fqkline 指数接口（{@code day} 键，无复权）。落 {@link IndexKLineStore}。
 * 触发方式：启动 warmup + 定时任务增量维护（每次只补 latestDate 之后的数据）。
 *
 * <p><b>计数口径</b>（2026-11-19 修）：返回 0 根且没抛异常 ≠ 成功——限流放行但返回空
 * 也是 0 根。旧日志把这种码算进「ok」，于是出现「8335 bars collected (5 ok, 0 failed)」
 * 里 4 只是空响的误导。现在分三档：{@code ok}（拿到数据）/ {@code empty}（源端无数据）/
 * {@code failed}（异常）。
 */
public final class IndexKLineCollector {

    private static final Logger LOG = LoggerFactory.getLogger(IndexKLineCollector.class);

    /** 指数历史回补起点。 */
    public static final LocalDate HISTORY_SINCE = LocalDate.of(2020, 1, 1);

    /** 单轮采集结果：落库根数 + 三档计数（空响必须与成功分开，否则日志骗人）。 */
    public record CollectResult(int bars, int ok, int empty, int failed) {
        /** 整轮没拿到任何数据（首启判失败用）。 */
        public boolean nothingCollected() { return bars == 0; }
    }

    private final TencentKLineClient tencentKLineClient;
    private final IndexKLineStore indexStore;

    @Inject
    public IndexKLineCollector(TencentKLineClient tencentKLineClient, IndexKLineStore indexStore) {
        this.tencentKLineClient = tencentKLineClient;
        this.indexStore = indexStore;
    }

    /** 增量采集默认基准清单：每码补齐到今日。返回总落库条数。 */
    public int collectAll() {
        return collectAllDetailed().bars();
    }

    /** 增量采集默认基准清单（带三档计数）。 */
    public CollectResult collectAllDetailed() {
        return collectAndCount(IndexCode.DEFAULT_SET);
    }

    public int collect(List<String> prefixedCodes) {
        return collectAndCount(prefixedCodes).bars();
    }

    public CollectResult collectAndCount(List<String> prefixedCodes) {
        int total = 0;
        int ok = 0;
        int empty = 0;
        int failed = 0;
        List<String> failures = new ArrayList<>();
        for (String code : prefixedCodes) {
            try {
                int n = collectOne(code);
                total += n;
                if (n > 0) ok++;
                else empty++;
            } catch (Exception e) {
                LOG.warn("IndexKLineCollector: {} failed: {}", code, e.getMessage());
                failures.add(code);
                failed++;
            }
        }
        LOG.info("IndexKLineCollector: {} bars collected ({} ok, {} empty, {} failed{})",
            total, ok, empty, failed,
            failures.isEmpty() ? "" : " — " + failures);
        return new CollectResult(total, ok, empty, failed);
    }

    /** 单只指数：从 latestDate+1（或历史起点）补齐到今日。 */
    public int collectOne(String prefixedCode) {
        LocalDate from = indexStore.latestDate(prefixedCode).map(d -> d.plusDays(1))
            .orElse(HISTORY_SINCE);
        LocalDate to = com.jujin.harness.market.TimeUtils.nowCn();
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
