package com.jujin.harness.market.bootstrap;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.service.DataReadinessService;

import com.jujin.harness.market.collector.DataBackfillService;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 首次启动自举 — 发布包落地时数据库是空的，本类负责把它填到"能干活"的状态。
 *
 * <p><b>不用等用户手动点</b>：全新部署启动后，用户看到的第一屏是空图表、空评分榜、
 * 0 只候选。历史上这些都得靠手动 {@code POST /api/data/backfill}——而回填阶段要跑
 * 数千只票 × 八个阶段，没人会在第一次打开页面时先去读文档找这个接口。
 *
 * <p><b>职责边界</b>：K 线由同线程先跑的 {@code DataCollector.collectIfStale} 负责
 * （它按 KLINE_HISTORY_SINCE 全史拉取，深度足够）；本类补的是 warmup <b>完全不碰</b>的
 * 基本面 / 新闻 / 资金流 / 公告。分开做的原因是写冲突：回填的 K 线阶段与
 * {@code DataCollector} 各自有并发闸但互不感知，同时跑会对同码双写。
 *
 * <p><b>判定"空库"用廉价计数</b>（不是 {@code DataReadinessService.check()}——那个要
 * 逐股扫全表，几分钟）：{@code fin_data} 总行数 &lt; 1000 → 视为基本面未初始化。
 *
 * <p>开关：{@code -Dfreeway.data.firstboot.skip=true} 跳过（测试与离线环境用）。
 */
public final class FirstBootInitializer {

    private static final Logger LOG = LoggerFactory.getLogger(FirstBootInitializer.class);

    /** fin_data 行数低于此值 → 基本面未初始化。 */
    private static final int FUNDAMENTALS_ROWS_MIN = 1_000;

    private final DataBackfillService backfill;
    private final FundamentalsStore finDataStore;
    private final StockInfoIndex stockInfoIndex;

    @Inject
    public FirstBootInitializer(DataBackfillService backfill,
                                FundamentalsStore finDataStore, StockInfoIndex stockInfoIndex) {
        this.backfill = backfill;
        this.finDataStore = finDataStore;
        this.stockInfoIndex = stockInfoIndex;
    }

    /**
     * 判定并执行首次自举（<b>同步</b> — 调用方已在后台线程里，进度经
     * {@code GET /api/data/backfill/progress} 可观测）。
     *
     * @return 本轮触发的阶段集合（空 = 无需自举）
     */
    public Set<String> initializeIfEmpty() {
        if (Boolean.getBoolean("freeway.data.firstboot.skip")) {
            LOG.info("首次自举跳过（freeway.data.firstboot.skip=true）");
            return Set.of();
        }
        if (com.jujin.harness.market.collector.FirstRunGate.pending()) {
            LOG.info("首次自举让路 — 首启未完成（ready 后由后台补数接管）");
            return Set.of();
        }
        if (backfill.isRunning()) {
            LOG.info("首次自举跳过 — 回填已在运行中");
            return Set.of();
        }

        var phases = missingPhases();
        if (phases.isEmpty()) {
            LOG.info("首次自举无需执行 — 基本面/资讯数据已存在");
            return Set.of();
        }

        var codes = stockInfoIndex.allCnCodes();
        if (codes.isEmpty()) {
            LOG.warn("首次自举跳过 — 股票索引为空（东财/新浪均不可达），源恢复后重启会自动补");
            return Set.of();
        }

        LOG.info("首次自举启动: {} 个阶段 {}, 覆盖 {} 只 CN 股票（进度见 "
            + "GET /api/data/backfill/progress）", phases.size(), phases, codes.size());
        try {
            backfill.backfill(phases, codes, null);
            LOG.info("首次自举完成: {}", phases);
        } catch (Exception e) {
            LOG.error("首次自举失败（可手动重试 POST /api/data/backfill）: {}", e.getMessage(), e);
        }
        return phases;
    }

    /** 廉价探测缺失阶段。返回空集合 = 已有数据，无需自举。 */
    Set<String> missingPhases() {
        int finRows = finDataStore.totalCount();
        var phases = plan(finRows);
        if (!phases.isEmpty())
            LOG.info("首次自举判定: 基本面仅 {} 行（阈值 {}）→ 补齐 {}", finRows,
                FUNDAMENTALS_ROWS_MIN, phases);
        return phases;
    }

    /**
     * 自举计划（纯函数，便于单测边界）：{@code finRows} 是 fin_data 现有行数。
     * 返回空 = 无需自举；否则给出要跑的阶段。
     */
    static Set<String> plan(int finRows) {
        if (finRows >= FUNDAMENTALS_ROWS_MIN) return Set.of();
        var phases = new LinkedHashSet<String>();
        phases.add("fundamentals");
        // 诊断增强项 — 空库时一并补齐（回填逐码有新鲜度跳过，已齐的码零开销）
        phases.add("news");
        phases.add("fundflow");
        phases.add("announcements");
        return phases;
    }
}
