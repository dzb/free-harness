package com.jujin.harness.market.cache;

import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.DataUtils;
import java.time.Instant;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Date-keyed news cache for point-in-time backtest replay.
 * Files: {@code ~/.free-harness/market/news/{bucket}/{code}.jsonl} — 按 code 哈希分 256 桶。
 * Each line: {"date":"2026-06-25","ts":"...","title":"...","text":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class NewsCache extends DateCacheBase {

    /** 每代码新闻缓存行数上限 — 约 2 周滚动窗口（单次抓取 50 条 × 数次诊断）。 */
    private static final int MAX_NEWS_LINES = 200;

    /** 测试用：旧路径形状（baseDir/market/news），与既有测试断言对齐。 */
    public NewsCache(java.nio.file.Path baseDir) {
        super(baseDir.resolve("market"), "news");
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public NewsCache() {
        super(com.jujin.harness.kernel.DataLayout.cacheDir(), "news");
    }

    @Override protected boolean sharded() { return true; }

    @Override protected String cacheId() { return "news"; }

    /** Append articles for a stock. 滚动保留最新 {@value #MAX_NEWS_LINES} 行（快照语义上限）。 */
    public void append(String code, List<NewsClient.NewsArticle> articles, LocalDate fetchDate) {
        if (articles.isEmpty()) return;

        // 一次性迁移旧平面文件（回测历史数据）→ 分片桶；与读写同线程串行，保证不回填时也能被读到
        migrateLegacyOnce(code);

        var newLines = new ArrayList<String>();
        String ts = Instant.now().toString();
        for (var a : articles) {
            if (a.date() == null) continue;
            newLines.add("{\"date\":\"" + DataUtils.escapeJson(a.date().toString())
                + "\",\"ts\":\"" + ts
                + "\",\"title\":\"" + DataUtils.escapeJson(a.title())
                + "\",\"text\":\"" + DataUtils.escapeJson(a.summary())
                + "\"}");
        }
        if (!newLines.isEmpty()) {
            appendRollingAsync(file(code), newLines, MAX_NEWS_LINES);
        }
    }

    /** Query news as-of a specific date (articles published on or before date). */
    public List<String> query(String code, LocalDate asOf) {
        return datedEntries(code, asOf, obj ->
            obj.getString("title") + " — " + obj.getString("text"))
            .stream().map(Map.Entry::getValue).toList();
    }

    /** Earliest article date (首行). Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        return scanDates(code, (a, b) -> a);
    }

    /** Latest article date (末行) for freshness detection. Empty if no cache file. */
    /** 该股缓存日期数（数据路由 coverage 判定用；asOf=今天，未来行不计）。 */
    public long count(String code) {
        try { return query(code, com.jujin.harness.market.TimeUtils.nowCn()).size(); }
        catch (Exception e) { return 0; }
    }

    /** 最新缓存日期。 */
    public Optional<LocalDate> latestDate(String code) {
        return scanDates(code, (a, b) -> b);
    }
}