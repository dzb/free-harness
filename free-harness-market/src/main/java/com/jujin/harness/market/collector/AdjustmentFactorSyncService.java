package com.jujin.harness.market.collector;

import com.jujin.harness.market.DataUtils;

import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 复权因子同步服务 — 标准前复权/原始价比值生成每日因子 → adjustment_factors 表。
 *
 * <p>V2 raw+复权因子方案的关键环节（见 {@code docs/data-layer-v2.md} §4.2）：
 * 日线存原始价，本服务在口径切换时用 {@code factor(t) = qfq(t)/raw(t)} 生成
 * 每日因子（与腾讯 qfqday / 同花顺官方 forward 实测一致，均标准算法），
 * 之后读取侧本地计算复权价，不再依赖任何源的复权行为。
 *
 * <p>后续（V2-E）hithink 全市场复权因子 dump（含配股）可直接灌入同一张表
 * 替换因子源 — 因子与行情源彻底解耦。
 *
 * <p>调用时机：数据采集/回填写库后调用 {@link #syncFromRatioIfMissing}（幂等，
 * 已有因子则跳过）。失败只告警不阻塞写库（因子缺失时读取侧降级返回 raw）。
 */
public final class AdjustmentFactorSyncService {

    private static final Logger LOG = LoggerFactory.getLogger(AdjustmentFactorSyncService.class);

    private final TencentKLineClient tencent;
    private final HiThinkClient hiThink;

    /**
     * 因子同步的<b>私有池</b> DB 面（2026-11-20 缺陷修复）：此前直接注入共享
     * `Database`（market.db 主池）的三个 store——主采集线程逐股持写事务，
     * factor-sync 虚拟线程在事务活跃期间读/写共享池会被 freeway 跨线程守卫
     * 直接拒绝（"Another thread holds an active transaction"），单实例启动
     * 每次采集刷 ERROR 且双向互相拒（主线程 KLineStore 查询也被 factor-sync
     * 事务拒）。现改为本服务私有一份连接池（同文件，WAL + busy_timeout 隔离
     * 并发），freeway 报错信息即推荐此路（"use a separate Database instance"）。
     * 写闸门仍经 {@code DbWriteGate.LOCK} 共享静态锁跨池串行。
     */
    private volatile Stores stores;

    record Stores(Database db, AdjustmentFactorStore factorStore,
                          CorporateEventStore eventStore, KLineStore klineStore) {}

    private Stores stores() {
        Stores s = stores;
        if (s != null) return s;
        synchronized (this) {
            if (stores == null) {
                var file = com.jujin.harness.kernel.DataLayout.marketDb();
                try { java.nio.file.Files.createDirectories(file.getParent()); } catch (Exception ignored) { }
                Database db = Database.create(PoolConfig.defaults(
                    com.jujin.harness.kernel.DataLayout.sqliteUrl(file), "sa", ""));
                var fs = new AdjustmentFactorStore(db);       // ensureTable（幂等 DDL）
                stores = new Stores(db, fs, new CorporateEventStore(db), new KLineStore(db, fs));
            }
            return stores;
        }
    }

    /** 测试专用：私有池 holder（AdjustmentFactorSyncIsolationTest 预置因子行用）。 */
    Stores storesForTest() { return stores(); }

    /** 容器停机释放私有池（DataModule data.cache.shutdown 调用）。 */
    public void close() {
        Stores s = stores;
        if (s != null) {
            try { s.db().close(); } catch (Exception ignored) { }
            stores = null;
        }
    }

    private final ConcurrentHashMap<String, Long> lastSyncedAt = new ConcurrentHashMap<>();
    private static final long SYNC_MIN_INTERVAL_MS = 24 * 3600_000L;

    /**
     * 因子同步全局并发闸门 — 采集/回填对缺因子股票无界 spawn 同步线程，
     * 每只同步需 4~6 次源请求（qfq+raw 全史翻页）；若全部并发会挤占主采集的
     * 源限流槽，导致全市场补齐变慢一个量级。此处限 3 并发，剩余排队等候。
     */
    private static final java.util.concurrent.Semaphore SYNC_PERMITS =
        new java.util.concurrent.Semaphore(3);

    @Inject
    public AdjustmentFactorSyncService(TencentKLineClient tencent, HiThinkClient hiThink) {
        this.tencent = tencent;
        this.hiThink = hiThink;
    }

    /**
     * 开放事件链路：事件表 → 每日因子（手动/任意源触发复权）。
     *
     * <p>读取该股全部事件 + 本地 raw 日线 → {@link AdjustmentFactorStore#generateFactorsFromEvents}
     * 生成每日因子 → 写入因子表。raw 缺失时用腾讯拉取补齐。
     *
     * @return 生成的因子行数（0 = 无事件/数据不足）
     */
    public int syncFromEvents(String code) {
        var st = stores();
        var events = st.eventStore().events(code, Market.CN);
        if (events.isEmpty()) return 0;
        try {
            var raw = st.klineStore().query(code, Market.CN, KLineStore.Period.DAILY,
                DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_NONE);
            if (raw.isEmpty() && !TencentKLineClient.isBlocked()) {
                raw = tencent.fetchDay(code, DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn());
            }
            if (raw.isEmpty()) return 0;
            List<AdjustmentFactorStore.Factor> factors =
                AdjustmentFactorStore.generateFactorsFromEvents(raw, events);
            if (factors.isEmpty()) return 0;
            int n = stores().factorStore().upsertFactors(code, Market.CN, factors);
            LOG.info("Factor sync {}: {} daily factors from {} events (source={})", code, n,
                events.size(), events.get(0).source());
            return n;
        } catch (Exception e) {
            LOG.warn("Event-based factor sync failed for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    /**
     * 强制比值法重算（开放机制的重算入口）— 无视已有因子，删除后重新
     * 用「腾讯 qfq/raw」比值生成每日因子（腾讯 WAF 冷却时回退同花顺官方
     * forward/raw 比值，官方口径与腾讯实测一致）。用于手动事件测试后恢复完整因子。
     *
     * @return 生成的因子行数
     */
    public int forceSyncFromRatio(String code) {
        stores().factorStore().deleteFactors(code, Market.CN);
        lastSyncedAt.remove(code);
        if (TencentKLineClient.isBlocked()) {
            // 腾讯冷却：改用同花顺官方 forward 比值重建（同标准算法，不依赖腾讯）
            List<KLineBar> raw = stores().klineStore().query(code, Market.CN, KLineStore.Period.DAILY,
                DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_NONE);
            if (!raw.isEmpty()) {
                int n = syncFromHithinkRatio(code, raw);
                if (n > 0) return n;
            }
        }
        return syncFromRatioIfMissing(code);
    }

    /** 直接写入因子（口径切换时用存量 qfq 生成，零额外请求）。 */
    public int upsertFactors(String code, Market market, List<AdjustmentFactorStore.Factor> factors) {
        return stores().factorStore().upsertFactors(code, market, factors);
    }

    /**
     * 按需同步单股每日因子 — 因子已存在或 24h 内同步过则跳过。
     * raw 数据可由调用方传入（主循环刚拉过时避免重复请求，省 1/3 限流压力）。
     *
     * @return 本次写入的因子行数（0 = 跳过/失败）
     */
    public int syncFromRatioIfMissing(String code) {
        return syncFromRatioIfMissing(code, null);
    }

    public int syncFromRatioIfMissing(String code, List<KLineBar> raw) {
        if (stores().factorStore().hasFactors(code, Market.CN)) return 0;
        Long last = lastSyncedAt.get(code);
        if (last != null && System.currentTimeMillis() - last < SYNC_MIN_INTERVAL_MS) return 0;
        lastSyncedAt.put(code, System.currentTimeMillis());
        SYNC_PERMITS.acquireUninterruptibly();
        try {
            if (TencentKLineClient.isBlocked()) return 0;
            String rawOrigin = "passed";
            if (raw == null || raw.isEmpty()) {
                // V2：本地 kline_daily 已存全史 raw（主存储）→ 优先读本地，只外拉 qfq 一条
                // 序列，省掉腾讯 raw 全史重拉（3 页请求）。仅在本地确为 NONE 口径且覆盖
                // 因子窗口起点时才可用：queryRaw 不按 adjust 过滤，存量 QFQ（双轨未切换）
                // 或混口径代码会直读/返回空，那不是 raw，必须回退腾讯全史兜底。
                raw = stores().klineStore().query(code, Market.CN, KLineStore.Period.DAILY,
                    DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_NONE);
                rawOrigin = "local";
                if (!isLocalRawUsable(raw)) {
                    raw = tencent.fetchDay(code, DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn());
                    rawOrigin = "tencent";
                }
                if (raw.isEmpty()) return 0;
            }
            var qfq = tencent.fetchQfq(code, DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn());
            if (qfq.isEmpty()) return 0;
            List<AdjustmentFactorStore.Factor> factors =
                AdjustmentFactorStore.factorsFromRatio(qfq, raw);
            if (factors.isEmpty()) return 0;
            int n = stores().factorStore().upsertFactors(code, Market.CN, factors);
            LOG.info("Factor sync {}: {} daily factors (qfq/raw ratio, raw={})", code, n, rawOrigin);
            return n;
        } catch (Exception e) {
            LOG.warn("Factor sync failed for {}: {}", code, e.getMessage());
            return 0;
        } finally {
            SYNC_PERMITS.release();
        }
    }

    /**
     * 本地序列是否可直接当 raw 用：确为 NONE 口径（首行 adjust 即表级口径，
     * queryRaw 单口径守卫保证全表一致）且覆盖到因子有效窗口起点
     * （数据地板 ± 30 天容差）。晚于此起点的序列无法区分
     * 「新股天然短史」与「老股被截断」— 保守回退腾讯全史兜底。
     */
    private static boolean isLocalRawUsable(List<? extends KLineBar> raw) {
        return raw != null && !raw.isEmpty()
            && KLineStore.ADJUST_NONE.equals(raw.get(0).adjust())
            && !raw.get(0).date().isAfter(DataCollector.klineHistorySince().plusDays(30));
    }

    /**
     * hithink(同花顺官方) 比值法补因子 — 腾讯 WAF 封禁时的替代路径。
     *
     * <p>用官方 forward(前复权)/raw(不复权) 比值生成每日因子 — 与腾讯
     * qfq/raw 同一标准算法(实测与同花顺官方 forward 100% 一致)。
     * raw 已由调用方写入本地，这里只补拉 forward 一条序列。
     *
     * @return 本次写入的因子行数（0 = 跳过/失败）
     */
    public int syncFromHithinkRatio(String code, List<KLineBar> rawBars) {
        if (stores().factorStore().hasFactors(code, Market.CN)) return 0;
        Long last = lastSyncedAt.get(code);
        if (last != null && System.currentTimeMillis() - last < SYNC_MIN_INTERVAL_MS) return 0;
        lastSyncedAt.put(code, System.currentTimeMillis());
        SYNC_PERMITS.acquireUninterruptibly();
        try {
            if (!hiThink.enabled()) return 0;
            var fwd = hiThink.historical(code, DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), "forward");
            if (fwd.isEmpty()) return 0;
            var qfq = new ArrayList<KLineBar>(fwd.size());
            for (var b : fwd) {
                qfq.add(new KLineStore.Bar(b.date(),
                    bd(b.open()), bd(b.high()), bd(b.low()), bd(b.close()),
                    b.volume() != null ? b.volume().longValue() : 0L,
                    b.turnover() != null ? BigDecimal.valueOf(b.turnover()) : BigDecimal.ZERO,
                    KLineStore.ADJUST_NONE));
            }
            List<AdjustmentFactorStore.Factor> factors =
                AdjustmentFactorStore.factorsFromRatio(qfq, rawBars);
            if (factors.isEmpty()) return 0;
            int n = stores().factorStore().upsertFactors(code, Market.CN, factors);
            LOG.info("Factor sync {}: {} daily factors (hithink forward/raw ratio)", code, n);
            return n;
        } catch (Exception e) {
            LOG.warn("hithink factor sync failed for {}: {}", code, e.getMessage());
            return 0;
        } finally {
            SYNC_PERMITS.release();
        }
    }

    private static BigDecimal bd(Double v) { return DataUtils.bdOrZero(v); }
}
