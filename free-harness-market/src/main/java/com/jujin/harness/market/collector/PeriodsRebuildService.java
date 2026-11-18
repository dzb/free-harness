package com.jujin.harness.market.collector;

import com.jujin.harness.market.store.KLineStore;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 周/月线存量修复服务 — 全市场逐码从日线重新派生并范围替换（{@link PeriodKLineDeriver}）。
 *
 * <p>背景：派生逻辑修复（幻影行 / ISO 周键碰撞 / 边界残 bar）只作用于此后派生窗口；
 * 400 天增量窗口之外的存量损坏行需要本服务一次性全量重建。重建只读本地日线，
 * 不访问外部数据源，单码开销为一次全史查询 + 聚合 + 批量写。
 *
 * <p>single-flight：同进程同时只允许一轮重建；重复触发返回 false。
 */
public final class PeriodsRebuildService {

    private static final Logger LOG = LoggerFactory.getLogger(PeriodsRebuildService.class);

    private final KLineStore klineStore;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger total = new AtomicInteger();
    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private volatile String marketLabel = "";

    @Inject
    public PeriodsRebuildService(KLineStore klineStore) {
        this.klineStore = klineStore;
    }

    /** 异步启动一轮重建 — 返回 false 表示已有任务在跑。 */
    public boolean start(Market market) {
        if (!running.compareAndSet(false, true)) return false;
        marketLabel = market.name();
        total.set(0); done.set(0); failed.set(0);
        Thread.ofVirtual().name("periods-rebuild").start(() -> {
            try {
                var codes = klineStore.coverageLastDates(market, KLineStore.Period.DAILY);
                if (codes == null || codes.isEmpty()) {
                    codes = klineStore.latestDatesByCode(market, KLineStore.Period.DAILY,
                        DataCollector.KLINE_HISTORY_SINCE);
                }
                total.set(codes.size());
                LocalDate to = com.jujin.harness.market.TimeUtils.nowCn();
                for (String code : codes.keySet()) {
                    try {
                        PeriodKLineDeriver.derive(klineStore, code, market,
                            DataCollector.KLINE_HISTORY_SINCE, to);
                        done.incrementAndGet();
                    } catch (Exception e) {
                        failed.incrementAndGet();
                        LOG.warn("Period rebuild failed for {}:{}: {}", market, code, e.getMessage());
                    }
                }
                LOG.info("Period rebuild {}: done={} failed={}", marketLabel, done.get(), failed.get());
            } catch (Exception e) {
                LOG.warn("Period rebuild aborted: {}", e.getMessage());
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    public Map<String, Object> status() {
        var out = new LinkedHashMap<String, Object>();
        out.put("running", running.get());
        out.put("market", marketLabel);
        out.put("total", total.get());
        out.put("done", done.get());
        out.put("failed", failed.get());
        return out;
    }
}
