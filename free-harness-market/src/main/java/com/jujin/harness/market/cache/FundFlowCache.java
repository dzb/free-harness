package com.jujin.harness.market.cache;

import com.jujin.harness.market.DataUtils;
import java.time.Instant;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.free-harness/market/fundflow/{bucket}/{code}.jsonl} — 按 code 哈希分 256 桶。
 * Each line: {"date":"2026-06-25","ts":"...","content":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundFlowCache extends DateCacheBase {

    /** 每代码资金流缓存行数上限 — 快照语义，约 8 个月滚动窗口。 */
    private static final int MAX_FUNDFLOW_LINES = 200;

    /** 测试用：旧路径形状（baseDir/market/fundflow），与既有测试断言对齐。 */
    public FundFlowCache(java.nio.file.Path baseDir) {
        super(baseDir.resolve("market"), "fundflow");
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public FundFlowCache() {
        super(com.jujin.harness.kernel.DataLayout.cacheDir(), "fundflow");
    }

    @Override protected boolean sharded() { return true; }

    @Override protected String cacheId() { return "fundflow"; }

    /** Append fund flow data for a stock on a specific date. 滚动保留最新 {@value #MAX_FUNDFLOW_LINES} 行。 */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;

        // 一次性迁移旧平面文件（回测历史数据）→ 分片桶
        migrateLegacyOnce(code);

        String line = "{\"date\":\"" + date + "\",\"ts\":\"" + Instant.now()
            + "\",\"content\":\"" + DataUtils.escapeJson(content) + "\"}";
        appendRollingAsync(file(code), List.of(line), MAX_FUNDFLOW_LINES);
    }

    /** Query fund flow data as-of a specific date, sorted by date. */
    public List<String> query(String code, LocalDate asOf) {
        return datedEntries(code, asOf, obj -> obj.getString("content")).stream()
            .sorted(Map.Entry.comparingByKey())
            .map(Map.Entry::getValue).toList();
    }

    /** Earliest fund flow date (最小日期). Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        return scanDates(code, (a, b) -> a.isBefore(b) ? a : b);
    }

    /** Latest stored fund-flow date (最大日期). */
    /** 该股缓存日期数（数据路由 coverage 判定用；asOf=今天，未来行不计）。 */
    public long count(String code) {
        try { return query(code, com.jujin.harness.market.TimeUtils.nowCn()).size(); }
        catch (Exception e) { return 0; }
    }

    /** 最新缓存日期。 */
    public Optional<LocalDate> latestDate(String code) {
        return scanDates(code, (a, b) -> a.isAfter(b) ? a : b);
    }
}