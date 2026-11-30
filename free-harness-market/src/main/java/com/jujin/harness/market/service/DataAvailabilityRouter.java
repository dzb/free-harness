package com.jujin.harness.market.service;
import com.jujin.harness.market.service.DataReadinessService;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 数据路由决策表 —— 路由原则的**单一代码真源**（data-router-design §1.1；
 * 原 DataRouterAbility javadoc 注释里的四行原则 + resolve_data 里的 if 合并归口）。
 *
 * <pre>
 *   结构化行情/财务 → 本地库 → 源 API 采集（web_search 永远做不了 OHLCV）
 *   实时报价        → 源 API 直连（不入路由——无本地态）
 *   叙事性信息      → 本地缓存 → 源 API（批量采集归调度器）
 *   一次性核验      → web_search + fetch（agent 判断职责，路由只管结构化数据）
 * </pre>
 *
 * <p>新鲜度阈值单一真源：KLINE 3 天（与 DataCollector stale 判定同源），
 * FUNDAMENTALS 按季报节奏 90 天，NEWS/FUND_FLOW 1 天。
 *
 * <p>{@link #ensure} 是"执行式"路由：STALE/MISSING 且可本地采集 → 触发 → 复核 →
 * 返回 after 决策（采集失败返回失败态决策，不重试——采集器自身有限流/单飞护栏）。
 * data_status 的 code 分支（只读）与 ensure_data（执行）共用本类——消双真源。
 */
public final class DataAvailabilityRouter {

    private static final Logger LOG = LoggerFactory.getLogger(DataAvailabilityRouter.class);

    public enum Topic { KLINE, FUNDAMENTALS, NEWS, FUND_FLOW }

    public enum Status { LOCAL_HIT, STALE, MISSING }

    public enum Path { LOCAL, COLLECT }   // WEB_ONLY 删除：叙事性 MISSING 由 ensure 采集（R2），web_search 是 agent 职责

    /** 单 topic 路由决策。 */
    public record Decision(Topic topic, Status status, Path path,
                           Optional<LocalDate> freshest, long localCount, String advice) {}

    /** K线新鲜度阈值——路由语义（3 天）；采集器 stale 判定走覆盖账本 lastTd，不同维度。 */
    public static final int KLINE_STALE_DAYS = 3;
    /** 季报节奏：按发布期 120 天内有一条记录即视为命中（报告期≠发布期，年报→Q1 空档+发布延迟）。 */
    public static final int FUNDAMENTALS_STALE_DAYS = 120;
    /** 叙事性数据隔日即旧。 */
    public static final int NARRATIVE_STALE_DAYS = 1;

    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final DataCollector collector;
    private final FundamentalsRefreshService fundamentalsRefresh;
    private final NewsCache newsCache;
    private final FundFlowCache fundFlowCache;
    private final com.jujin.harness.market.DataFeed dataFeed;

    @Inject
    public DataAvailabilityRouter(KLineStore klineStore, FundamentalsStore finDataStore,
                      DataCollector collector, FundamentalsRefreshService fundamentalsRefresh,
                      NewsCache newsCache, FundFlowCache fundFlowCache,
                      com.jujin.harness.market.DataFeed dataFeed) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.collector = collector;
        this.fundamentalsRefresh = fundamentalsRefresh;
        this.newsCache = newsCache;
        this.fundFlowCache = fundFlowCache;
        this.dataFeed = dataFeed;
    }

    /** 单 topic 路由决策。 */
    public Decision decide(String code, Topic topic) {
        return switch (topic) {
            case KLINE -> decideKLine(code);
            case FUNDAMENTALS -> decideFundamentals(code);
            case NEWS -> decideNarrative(code, topic, newsCache.latestDate(code), newsCache.count(code));
            case FUND_FLOW -> decideNarrative(code, topic, fundFlowCache.latestDate(code), fundFlowCache.count(code));
        };
    }

    /** 全 topic 决策（data_status 传 code 时的数据源）。
     *  新鲜度双口径说明（轮次 2 审计裁决）：本类是<b>路由决策</b>口径（NARRATIVE_STALE_DAYS=1，
     *  叙事类隔天即旧，触发补数）；{@code DataReadinessService} 是<b>就绪判定</b>口径
     *  （NEWS_FRESH_DAYS=7，新闻源质量差，7 天内算覆盖）。二者刻意不同，勿合并。 */
    public List<Decision> decideAll(String code) {
        var out = new ArrayList<Decision>();
        for (Topic t : Topic.values()) out.add(decide(code, t));
        return out;
    }

    /**
     * 执行式路由：STALE/MISSING 且采集路径可达 → 触发采集 → 复核返回 after 决策。
     * LOCAL_HIT 直接返回（无副作用）；NEWS/FUND_FLOW 单码采集入口在 R2 接通——
     * 当前返回原决策 + advice 指向批量采集。
     */
    public Decision ensure(String code, Topic topic) throws IOException {
        var before = decide(code, topic);
        if (before.status() == Status.LOCAL_HIT) return before;
        // 采集闸预检（审计 P1-6）：占闸时快速返回 busy 决策，不让 120s 工具超时
        // 白等一轮（ToolRuntime 超时不回收 collectOne 的 CAS 闸）
        if (topic == Topic.KLINE && collector != null && collector.isCollecting())
            return withAdvice(before, before, "采集繁忙（全局采集闸占用）— 稍后重试");
        try {
            switch (topic) {
                case KLINE -> collector.collectOne(code);
                // P0 修正（审计）：ensureFresh 是异步 fire-and-forget 且有 1h 冷却/批次门控——
                // 有界轮询观察 fin_data 变化，未变化时如实报告"已触发（可能被门控跳过）"，
                // 不再谎报"源无数据"
                case FUNDAMENTALS -> {
                    fundamentalsRefresh.ensureFresh(code);
                    var polled = pollFundamentals(code, before);
                    if (polled != null) return polled;
                    return withAdvice(before, before, "基本面刷新已触发（异步；可能处于 1h 冷却或批次满被跳过）"
                        + "——稍后 data_status 复核");
                }
                // R2：adapter fetch 自写缓存（EastMoneyNews/FundFlow 等按码 append）；
                // 空返回 = 源无数据（决策维持 + advice 说明）
                case NEWS -> {
                    if (dataFeed == null) return withAdvice(before, before, "DataFeed 不可用");
                    var items = dataFeed.fetch(com.jujin.harness.market.model.DataTopic.NEWS,
                        code, Market.CN);
                    var after = decide(code, topic);
                    return withAdvice(after, before, items.isEmpty()
                        ? "源无新数据（" + after.status() + " 维持）" : "已采集 " + items.size() + " 条入缓存");
                }
                case FUND_FLOW -> {
                    if (dataFeed == null) return withAdvice(before, before, "DataFeed 不可用");
                    var items = dataFeed.fetch(com.jujin.harness.market.model.DataTopic.FUND_FLOW,
                        code, Market.CN);
                    var after = decide(code, topic);
                    return withAdvice(after, before, items.isEmpty()
                        ? "源无新数据（" + after.status() + " 维持）" : "已采集 " + items.size() + " 条入缓存");
                }
            }
        } catch (IOException e) {
            LOG.warn("ensure {} {} collect failed: {}", code, topic, e.getMessage());
            // 采集闸 busy 已在入口预检——此处的 IOException 是真失败（审计 P1-5）
            return withAdvice(before, before, "采集失败: " + e.getMessage());
        } catch (Exception e) {
            LOG.warn("ensure {} {} collect failed: {}", code, topic, e.getMessage());
            return withAdvice(before, before, "采集失败: " + e.getMessage());
        }
        var after = decide(code, topic);
        return withAdvice(after, before, after.status() == Status.LOCAL_HIT
            ? "采集后复核命中" : "采集已执行但仍 " + after.status() + "（源可能无数据或滞后）");
    }

    /** 有界轮询基本面变化（3×2s）——变化则返回复核决策，未变化返回 null。 */
    private Decision pollFundamentals(String code, Decision before) throws InterruptedException {
        for (int i = 0; i < 3; i++) {
            Thread.sleep(2000);
            var after = decide(code, Topic.FUNDAMENTALS);
            if (after.localCount() != before.localCount()
                || !after.freshest().equals(before.freshest())) {
                return withAdvice(after, before, "基本面已刷新（复核命中）");
            }
        }
        return null;
    }

    /** advice 拼接（保留 after 自身建议 + 前置 before 对比——不覆盖，审计 P2-14）。 */
    private Decision withAdvice(Decision after, Decision before, String extra) {
        String base = after.advice() != null && !after.advice().isBlank() ? after.advice() : "";
        String combined = base.isBlank() ? extra : extra + "；" + base;
        return new Decision(after.topic(), after.status(), after.path(), after.freshest(),
            after.localCount(), "before: " + before.status() + " → after: " + after.status()
                + "。" + combined);
    }

    // ── 决策实现 ────────────────────────────────────────────

    private Decision decideKLine(String code) {
        var last = klineStore.latestDate(code, Market.CN, KLineStore.Period.DAILY);
        long bars = klineStore.count(code, Market.CN, KLineStore.Period.DAILY);
        if (bars == 0 || last.isEmpty())
            return new Decision(Topic.KLINE, Status.MISSING, Path.COLLECT, last, bars,
                "K线缺失——采集入库（web_search 不能提供结构化 OHLCV）");
        if (last.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(KLINE_STALE_DAYS)))
            return new Decision(Topic.KLINE, Status.STALE, Path.COLLECT, last, bars,
                "K线滞后（最新 " + last.get() + "）——增量补采；web_search 可查最新收盘价作临时参考");
        return new Decision(Topic.KLINE, Status.LOCAL_HIT, Path.LOCAL, last, bars,
            "本地命中且新鲜（截至 " + last.get() + "）");
    }

    private Decision decideFundamentals(String code) {
        int rows = finDataStore != null ? finDataStore.count(code) : 0;
        if (rows == 0)
            return new Decision(Topic.FUNDAMENTALS, Status.MISSING, Path.COLLECT, Optional.empty(), rows,
                "基本面缺失——源 API 采集（FundamentalsRefresh）；web_search 不可替代结构化数据");
        var latest = finDataStore.latestReportDate(code);
        if (latest.isPresent() && latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(FUNDAMENTALS_STALE_DAYS)))
            return new Decision(Topic.FUNDAMENTALS, Status.STALE, Path.COLLECT, latest, rows,
                "基本面陈旧（最新报告 " + latest.get() + "）——ensureFresh 刷新");
        return new Decision(Topic.FUNDAMENTALS, Status.LOCAL_HIT, Path.LOCAL, latest, rows,
            "本地命中（" + rows + " 行" + latest.map(d -> "，最新 " + d).orElse("") + "）");
    }

    private Decision decideNarrative(String code, Topic topic,
                                     Optional<LocalDate> latest, long count) {
        if (count == 0 || latest.isEmpty())
            return new Decision(topic, Status.MISSING, Path.COLLECT, latest, count,
                topic + " 缓存缺失——ensure 触发单码采集；web_search 可临时补充");
        if (latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(NARRATIVE_STALE_DAYS)))
            return new Decision(topic, Status.STALE, Path.COLLECT, latest, count,
                topic + " 滞后（最新 " + latest.get() + "）——等待批量采集或 web_search 临时补充");
        return new Decision(topic, Status.LOCAL_HIT, Path.LOCAL, latest, count,
            "缓存命中（最新 " + latest.get() + "）");
    }

    private Decision withAdvice(Decision d, String advice) {
        return new Decision(d.topic(), d.status(), d.path(), d.freshest(), d.localCount(), advice);
    }
}
