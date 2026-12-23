package com.jujin.harness.app.backtest;
import com.jujin.harness.backtest.report.BacktestResultWriter;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 权重标定服务 — 网格搜索（旧 {@code fa cal} 的服务端重建；CLI 删除后能力断档）。
 *
 * <p>机制：对一组数值旋钮做笛卡尔积，每格临时设系统属性 → 经插件构造全新策略 →
 * 跑完整回测 → 收集指标矩阵 → 恢复属性。结果落盘
 * {@code outputs/backtest/calibration/<ts>/matrix.json}。
 *
 * <p><b>QFQ 口径教训（2026-11-01 事故，写进实现不许再犯）</b>：标定结论必须产自
 * QFQ 对齐后的路径——回测走 {@link KLineMarketDataAccess}（本地按因子表算复权价，
 * 与逐股路径同口径）。若未来有人把标定接到 raw 直读的批量评分路径上，结论作废。
 *
 * <p>旋钮族即 {@code value.entryValueMin / value.entryFundMin / value.valuationMin /
 * value.entryPct / value.brick* / value.ddGuard*} 等系统属性（各策略实现自读）。
 * 通用性优先：grid 是 {@code 旋钮名 → 取值列表} 的任意组合。
 */
public final class ParameterCalibrationService {

    private static final Logger LOG = LoggerFactory.getLogger(ParameterCalibrationService.class);

    /** 单格结果；status=ok/failed/stopped（stopped 带指标但不参与成功排名）。 */
    public record Cell(Map<String, String> knobs, Map<String, Object> metrics, String error,
                       String status, Map<String, Object> outcome,
                       Map<String, Object> universeCoverage) {
        public Cell(Map<String, String> knobs, Map<String, Object> metrics, String error) {
            this(knobs, metrics, error, error == null ? "ok" : "failed", null, null);
        }

        public Cell(Map<String, String> knobs, Map<String, Object> metrics, String error,
                    String status, Map<String, Object> outcome) {
            this(knobs, metrics, error, status, outcome, null);
        }

        public boolean isStopped() { return "stopped".equals(status); }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("knobs", knobs);
            m.put("status", status);
            if (metrics != null) m.put("metrics", metrics);
            if (outcome != null) m.put("outcome", outcome);
            if (universeCoverage != null) m.put("universeCoverage", universeCoverage);
            if (error != null) m.put("error", error);
            return m;
        }
    }

    public record CalibrationReport(String id, String strategyId, String start, String end,
                                    int cells, int ok, int failed, long elapsedMs,
                                    List<Cell> rows, double maxDrawdownPct) {
        /** 兼容旧 9 参构造。 */
        public CalibrationReport(String id, String strategyId, String start, String end,
                                 int cells, int ok, int failed, long elapsedMs,
                                 List<Cell> rows) {
            this(id, strategyId, start, end, cells, ok, failed, elapsedMs, rows,
                com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT);
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("strategyId", strategyId);
            m.put("start", start);
            m.put("end", end);
            m.put("cells", cells);
            m.put("ok", ok);
            m.put("failed", failed);
            m.put("stopped", rows.stream().filter(Cell::isStopped).count());
            m.put("elapsedMs", elapsedMs);
            m.put("maxDrawdownPct", maxDrawdownPct);
            m.put("rows", rows.stream().map(Cell::toJson).toList());
            return m;
        }
    }

    private final BacktestEngine engine;
    private final KLineMarketDataAccess marketData;
    private final BacktestResultWriter serializer;
    private final EventBus eventBus;
    private final StrategyPluginRegistry registry;
    private final Path dataRoot;
    private final com.jujin.harness.market.store.UniverseHistoryStore universeHistory;

    private volatile boolean running;
    private final ConcurrentHashMap<String, CalibrationReport> reports = new ConcurrentHashMap<>();

    public ParameterCalibrationService(BacktestEngine engine, KLineMarketDataAccess marketData,
                                    BacktestResultWriter serializer, EventBus eventBus,
                                    StrategyPluginRegistry registry,
                                    @Inject("dataRoot") Path dataRoot) {
        this(engine, marketData, serializer, eventBus, registry, dataRoot, null);
    }

    @Inject
    public ParameterCalibrationService(BacktestEngine engine, KLineMarketDataAccess marketData,
                                    BacktestResultWriter serializer, EventBus eventBus,
                                    StrategyPluginRegistry registry,
                                    @Inject("dataRoot") Path dataRoot,
                                    com.jujin.harness.market.store.UniverseHistoryStore universeHistory) {
        this.engine = engine;
        this.marketData = marketData;
        this.serializer = serializer;
        this.eventBus = eventBus;
        this.registry = registry;
        this.dataRoot = dataRoot;
        this.universeHistory = universeHistory;
    }

    public boolean isRunning() { return running; }

    /**
     * 提交标定（202 语义）— 后台虚拟线程跑 {@link #calibrate}，报告可经
     * {@link #getReport} 轮询或磁盘回读。参数校验在提交线程同步完成。
     */
    public String submitAsync(String strategyId, String start, String end,
                              double capital, Map<String, List<String>> grid) {
        return submitAsync(strategyId, start, end, capital, grid,
            com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT);
    }

    /** 带停止阈值的提交；阈值随报告记录并可复现。 */
    public String submitAsync(String strategyId, String start, String end,
                              double capital, Map<String, List<String>> grid,
                              double maxDrawdownPct) {
        if (running) throw new IllegalStateException("标定已在运行中");
        if (grid == null || grid.isEmpty()) throw new IllegalArgumentException("grid 为空");
        int total = 1;
        for (var e : grid.entrySet()) total *= Math.max(1, e.getValue().size());
        if (total > 200) throw new IllegalArgumentException("网格 " + total + " 格过大（上限 200）— 拆分批次");
        if (BacktestGuard.isRunning()) throw new IllegalStateException("回测正在运行 — 标定需要独占引擎");
        String id = "cal-" + Long.toHexString(System.currentTimeMillis());
        Thread.ofVirtual().name("calibration-" + id).start(() -> {
            try {
                var report = calibrate(strategyId, start, end, capital, grid, id,
                    maxDrawdownPct);
                reports.put(id, report);
            } catch (Exception e) {
                LOG.error("标定 {} 失败: {}", id, e.getMessage(), e);
            }
        });
        return id;
    }

    /** 报告：先内存后磁盘（进程重启后仍可查历史矩阵）。 */
    public java.util.Optional<CalibrationReport> getReport(String id) {
        var r = reports.get(id);
        if (r != null) return java.util.Optional.of(r);
        Path f = dataRoot.resolve("outputs/backtest/calibration").resolve(id).resolve("matrix.json");
        if (!Files.isRegularFile(f)) return java.util.Optional.empty();
        try {
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                Files.readString(f, StandardCharsets.UTF_8));
            // 磁盘回读只给原始 JSON（重建 record 反序列化不值得）
            return java.util.Optional.of(new CalibrationReport(
                id, obj.getString("strategyId"), obj.getString("start"), obj.getString("end"),
                intOr(obj, "cells"), intOr(obj, "ok"), intOr(obj, "failed"),
                longOr(obj, "elapsedMs"), List.of(),
                obj.get("maxDrawdownPct") instanceof Number n
                    ? n.doubleValue()
                    : com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT));
        } catch (Exception e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * 跑一轮网格标定（<b>同步</b>——单格回测分钟级 × 格数，调用方放后台线程；
     * 全程持 BacktestGuard 租约，与回测/调度互斥）。
     *
     * @param grid 旋钮名 → 取值列表（字符串形式，如
     *             {@code {"value.entryValueMin":["45","55"], "value.brickPct":["0.03","0.04"]}}）
     */
    public CalibrationReport calibrate(String strategyId, String start, String end,
                                       double capital, Map<String, List<String>> grid) throws Exception {
        return calibrate(strategyId, start, end, capital, grid,
            com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT);
    }

    public CalibrationReport calibrate(String strategyId, String start, String end,
                                       double capital, Map<String, List<String>> grid,
                                       double maxDrawdownPct) throws Exception {
        return calibrate(strategyId, start, end, capital, grid,
            "cal-" + Long.toHexString(System.currentTimeMillis()), maxDrawdownPct);
    }

    /** 单次标定主体 — 提交/同步入口共用同一个 id，磁盘与内存报告不会分叉。 */
    private CalibrationReport calibrate(String strategyId, String start, String end,
                                        double capital, Map<String, List<String>> grid,
                                        String id, double maxDrawdownPct) throws Exception {
        if (running) throw new IllegalStateException("标定已在运行中");
        if (grid == null || grid.isEmpty()) throw new IllegalArgumentException("grid 为空");
        var knobs = new ArrayList<>(grid.entrySet());
        int total = 1;
        for (var e : knobs) total *= Math.max(1, e.getValue().size());
        if (total > 200) throw new IllegalArgumentException("网格 " + total + " 格过大（上限 200）— 拆分批次");

        if (!BacktestGuard.begin()) throw new IllegalStateException("回测正在运行 — 标定需要独占引擎");
        running = true;
        long t0 = System.currentTimeMillis();
        // 备份将被改动的系统属性，跑完恢复（进程级副作用必须复原）
        var backup = new LinkedHashMap<String, String>();
        for (var e : knobs)
            for (String v : e.getValue())
                backup.putIfAbsent(e.getKey(), System.getProperty(e.getKey()));

        var rows = new ArrayList<Cell>();
        try {
            int[] idx = new int[knobs.size()];
            for (int cell = 0; cell < total; cell++) {
                // 设置本格旋钮
                var cellKnobs = new LinkedHashMap<String, String>();
                for (int k = 0; k < knobs.size(); k++) {
                    String name = knobs.get(k).getKey();
                    String value = knobs.get(k).getValue().get(idx[k]);
                    System.setProperty(name, value);
                    cellKnobs.put(name, value);
                }
                try {
                    BacktestResult r = runOnce(strategyId, start, end, capital, maxDrawdownPct);
                    boolean stopped = r.outcome() != null && r.outcome().truncated();
                    rows.add(new Cell(cellKnobs, r.metrics() != null
                        ? r.metrics().toJson() : Map.of(),
                        stopped ? "回测提前终止: " + r.outcome().stopReason() : null,
                        stopped ? "stopped" : "ok",
                        r.outcome() != null ? r.outcome().toJson() : null,
                        r.universeCoverage() != null ? r.universeCoverage().toJson() : null));
                    LOG.info("标定 {}/{} {} → return={}", cell + 1, total, cellKnobs,
                        r.metrics() != null ? r.metrics().totalReturn() : "?");
                } catch (Exception e) {
                    rows.add(new Cell(cellKnobs, null, e.getMessage()));
                    LOG.warn("标定格失败 {}: {}", cellKnobs, e.getMessage());
                }
                // 进位（最右位最快变化）
                for (int k = knobs.size() - 1; k >= 0; k--) {
                    idx[k]++;
                    if (idx[k] < knobs.get(k).getValue().size()) break;
                    idx[k] = 0;
                }
            }
        } finally {
            // 恢复系统属性
            for (var e : backup.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
            BacktestGuard.end();
            running = false;
        }
        var report = new CalibrationReport(id, strategyId, start, end,
            total, (int) rows.stream().filter(r -> r.error() == null).count(),
            (int) rows.stream().filter(r -> r.error() != null && !r.isStopped()).count(),
            System.currentTimeMillis() - t0, List.copyOf(rows), maxDrawdownPct);
        persist(id, report);
        reports.put(id, report);
        return report;
    }

    /** 单格回测 — 经插件全新构造策略（静态旋钮在构造时读取，这正是逐格设属性有效的原因）。 */
    private BacktestResult runOnce(String strategyId, String start, String end,
                                   double capital, double maxDrawdownPct) throws Exception {
        String canonical = BacktestRunService.canonicalStrategyId(strategyId, registry);
        boolean valueStrategy = "value".equals(canonical);
        var descriptor = (StrategyProvider) registry.require(canonical);
        var tradingStrategy = descriptor.createStrategy();
        var config = new BacktestConfig(LocalDate.parse(start), LocalDate.parse(end),
            capital, descriptor.benchmarkCode(), 0, maxDrawdownPct);
        // 与 BacktestRunService 同口径：heldDailyScoring 由插件声明，标定不得强制覆盖。
        var provider = descriptor.createScoringProvider(tradingStrategy)
            .withCounterStrikeBuyBack(!valueStrategy);
        // weeklyTrendConfirm default follows the strategy capability; do not force it by id.
        var portfolio = new BacktestPortfolio(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            valueStrategy, null, descriptor.pyramid());
        var result = engine.runPipelined(config, provider, marketData, portfolio, eventBus);
        if (universeHistory != null && result != null) {
            result = result.withUniverseCoverage(universeHistory.coverage(
                config.startDate(), config.endDate()));
        }
        return result;
    }

    private void persist(String id, CalibrationReport report) {
        try {
            // QFQ 口径提醒（见类注释）：本矩阵只可作为 QFQ 对齐路径上的结论
            Path dir = dataRoot.resolve("outputs/backtest/calibration").resolve(id);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("matrix.json"),
                com.jujin.freeway.commons.json.JsonUtils.toPrettyJson(report.toJson()),
                StandardCharsets.UTF_8);
            LOG.info("标定矩阵已落盘: {}", dir.resolve("matrix.json"));
        } catch (Exception e) {
            LOG.warn("标定矩阵落盘失败: {}", e.getMessage());
        }
    }

    private static int intOr(JsonObject o, String k) {
        try { Object v = o.get(k); return v instanceof Number n ? n.intValue()
            : Integer.parseInt(String.valueOf(v)); } catch (Exception e) { return 0; }
    }

    private static long longOr(JsonObject o, String k) {
        try { Object v = o.get(k); return v instanceof Number n ? n.longValue()
            : Long.parseLong(String.valueOf(v)); } catch (Exception e) { return 0L; }
    }

    /** 供诊断：最近落盘的标定 id 列表。 */
    public List<String> listReports() {
        Path dir = dataRoot.resolve("outputs/backtest/calibration");
        if (!Files.isDirectory(dir)) return List.of();
        try (var s = Files.list(dir)) {
            return s.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (Exception e) {
            return List.of();
        }
    }
}
