package com.jujin.harness.market.collector;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * raw 入库的唯一实现 — "口径切换判定 → 单事务删旧/写 NONE → 周月派生 → 因子同步"。
 *
 * <p>2026-11-16 重复清理：此前 {@code DataCollector.switchToRaw} 与
 * {@code DataBackfillService.tryTencentKLine} 各写一遍同一流程（审计：二写）。
 * 差异用 {@link Options} 表达，不靠复制：
 *
 * <table>
 *   <tr><th>维度</th><th>采集</th><th>回填</th></tr>
 *   <tr><td>写入方式</td><td>upsert（增量）</td><td>replace（整段重写）</td></tr>
 *   <tr><td>0 行语义</td><td>容忍</td><td>失败（"假 done"防护，审计 6.1）</td></tr>
 *   <tr><td>存量 qfq</td><td>先按 qfq:raw 比生成每日因子</td><td>同左：切换必须生成全史因子，失败则不删旧数据</td></tr>
 *   <tr><td>周/月派生</td><td>提交后全史重派生</td><td>同左：切换删除三周期后必须立即重建</td></tr>
 * </table>
 *
 * <p>两条不变量（必须保持）：
 * <ol>
 *   <li>删除 + 写入在同一事务（审计 F-23：旧实现两个独立提交，崩溃丢整股历史，
 *       WAL 读者可见"已删未插"空窗）</li>
 *   <li>qfq→raw 切换前先生成每日因子（否则历史复权链断裂）</li>
 * </ol>
 */
public final class KLineIngestService {

    private static final Logger LOG = LoggerFactory.getLogger(KLineIngestService.class);

    /**
     * 入库选项。
     *
     * @param replaceNotUpsert     true = replace（整段重写，回填）；false = upsert（增量，采集）
     * @param failOnZeroRows       写入 0 行是否视为失败（回填 true）
     * @param derivePeriods        非切换路径是否派生周/月线；切换路径强制派生
     * @param generateRatioFactors 保留兼容位；切换路径强制生成因子（安全不变量）
     */
    public record Options(boolean replaceNotUpsert, boolean failOnZeroRows,
                          boolean derivePeriods, boolean generateRatioFactors) {
        /** 采集路径（DataCollector.switchToRaw 语义）。 */
        public static Options collect() { return new Options(false, false, true, true); }
        /** 回填路径（DataBackfillService.tryTencentKLine 语义）。 */
        public static Options backfill() { return new Options(true, true, false, false); }
    }

    /**
     * 因子写入出口（采集/回填各自注入既有 sync service；null = 不写因子）。
     * 用接口而非直接依赖，保持本类与两个调用方都不新增构造依赖。
     */
    public interface FactorSink {
        /** qfq 切换前按比值生成的每日因子。 */
        void upsertRatioFactors(String code, List<AdjustmentFactorStore.Factor> factors);
        /** 提交后同步缺失因子（通常内部 spawn 虚拟线程）。 */
        void syncMissing(String code, List<KLineBar> rawBars);
    }

    private final KLineStore repo;
    private final FactorSink factors;

    public KLineIngestService(KLineStore repo, FactorSink factors) {
        this.repo = repo;
        this.factors = factors;
    }

    /**
     * 写入 raw bars（NONE 口径）。口径切换（删存量三周期）在同一事务内完成。
     *
     * @return 实际写入行数
     * @throws IllegalStateException {@code failOnZeroRows} 且写 0 行
     */
    public int ingestRaw(String code, List<KLineBar> rawBars, Options opts) {
        return ingestNormalized(code, rawBars, opts,
            com.jujin.harness.market.normalize.Sources.TENCENT).written();
    }

    /** 写入结果：真正写入行数 + 被 normalizer 拒绝（口径/结构不合法）的根数。 */
    public record IngestResult(int written, int rejected) {}

    /**
     * 带源口径的写入口（**所有写库路径的统一闸门**）：先用 {@link BarNormalizer}
     * 把源口径换到 canonical 并做入市校验，再写入。整批被拒 → 不抛错、返回 written=0，
     * 由调用方决定（回填路径会当"该段没写成"，绝不推进水位线）。
     */
    public IngestResult ingestNormalized(String code, List<KLineBar> rawBars, Options opts,
                                         com.jujin.harness.market.normalize.SourceSpec spec) {
        var normalized = com.jujin.harness.market.normalize.BarNormalizer.normalize(
            code, spec, rawBars);
        if (normalized.bars().isEmpty()) {
            if (normalized.rejected() > 0) {
                LOG.warn("[ingest] {} 全部 {} 根被 normalizer 拒绝（spec={}）",
                    code, normalized.rejected(), spec != null ? spec.name() : "null");
            }
            return new IngestResult(0, normalized.rejected());
        }
        return new IngestResult(ingestRawChecked(code, normalized.bars(), opts),
            normalized.rejected());
    }

    /** 原写入实现（已过 normalize）。 */
    private int ingestRawChecked(String code, List<KLineBar> rawBars, Options opts) {
        boolean hasQfq = repo.hasAdjust(code, Market.CN, KLineStore.Period.DAILY,
            KLineStore.ADJUST_QFQ);

        // ① qfq → raw 切换前：按重叠窗口比值生成每日因子（否则历史复权链断裂）。
        // 这是安全不变量，不随 collect/backfill 的 Options 关闭：因子生成失败时
        // 绝不能继续删除存量 QFQ（否则该股历史永久失去复权链）。
        if (hasQfq) {
            if (factors == null) {
                throw new IllegalStateException("QFQ→raw 切换缺少因子写入出口: " + code);
            }
            try {
                var qfqBars = repo.query(code, Market.CN, KLineStore.Period.DAILY,
                    DataCollector.klineHistorySince(), TimeUtils.nowCn());
                var fs = AdjustmentFactorStore.factorsFromRatio(qfqBars, rawBars);
                if (fs.isEmpty()) {
                    throw new IllegalStateException("QFQ 与 raw 无重叠日期，无法生成因子");
                }
                LOG.info("KlineIngest {}: generated {} daily factors from existing qfq",
                    code, fs.size());
                factors.upsertRatioFactors(code, fs);
            } catch (Exception e) {
                throw new IllegalStateException("QFQ→raw 因子生成失败，拒绝删除存量: " + code, e);
            }
        }

        // ② 删存量三周期（若有 qfq）+ 写 NONE —— 单事务（审计 F-23）
        var written = new int[]{0};
        repo.transactional(() -> {
            if (hasQfq) {
                LOG.info("KlineIngest {}: qfq→raw 切换，删除存量三周期", code);
                for (var p : KLineStore.Period.values()) repo.deleteCode(code, Market.CN, p);
            }
            written[0] = opts.replaceNotUpsert()
                ? repo.replace(rawBars, code, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE)
                : repo.upsert(rawBars, code, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE);
            if (opts.failOnZeroRows() && written[0] == 0) {
                throw new IllegalStateException("0 rows written for " + code);
            }
        });

        // ③ 周/月派生：切换路径强制（三周期刚被删除）；普通路径尊重 Options。
        if (hasQfq || opts.derivePeriods()) {
            int derived = PeriodKLineDeriver.derive(repo, code, DataCollector.klineHistorySince(),
                TimeUtils.nowCn());
            if (hasQfq && derived == 0) {
                LOG.warn("KlineIngest {}: qfq→raw 后周/月线未派生（日线可能不足）", code);
            }
        }

        // ④ 因子同步（提交后；切换路径已生成全史因子，仍补一次缺口）
        if (factors != null) factors.syncMissing(code, rawBars);
        return written[0];
    }

    /** amount 合并（qfq day 接口无成交额，写入前与存量合并且保留旧值）。 */
    public static List<KLineBar> mergeAmounts(List<? extends KLineBar> bars,
                                              Map<LocalDate, BigDecimal> amounts) {
        var out = new ArrayList<KLineBar>(bars.size());
        for (var b : bars) {
            var old = amounts.get(b.date());
            out.add(old != null && old.signum() > 0
                ? new KLineStore.Bar(b.date(), b.open(), b.high(), b.low(), b.close(),
                    b.volume(), old, b.adjust())
                : b);
        }
        return out;
    }
}
