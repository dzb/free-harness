package com.jujin.harness.strategy;

import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** known-debt P2：news/fundflow 内容摘要对同 size 且恢复 mtime 的覆盖必须变化（ctime 变化重算）。 */
class TransientContentDigestTest {

    @TempDir
    Path dir;

    @Test
    void sameSizeSameMtimeOverwriteChangesFingerprint() throws Exception {
        var news = new NewsCache(dir);
        var flow = new FundFlowCache(dir);
        Files.createDirectories(news.directory());
        Files.createDirectories(flow.directory());
        Path f = news.directory().resolve("bucket").resolve("600001.jsonl");
        Files.createDirectories(f.getParent());
        Files.writeString(f, "aaaa", StandardCharsets.UTF_8);
        var mtime = Files.getLastModifiedTime(f);
        var mtimeInstant = mtime.toInstant();

        var engine = new FactorEngine(null, null, flow, news, null, null, null);
        LocalDate asOf = LocalDate.of(2025, 3, 10);
        String before = engine.transientDataFingerprint(asOf);

        // 同 size 覆盖并恢复原 mtime：ctime 变化使摘要缓存失效并重算内容。
        Files.writeString(f, "bbbb", StandardCharsets.UTF_8);
        Files.setLastModifiedTime(f, mtime);
        assertEquals(mtimeInstant, Files.getLastModifiedTime(f).toInstant());
        String after = engine.transientDataFingerprint(asOf);
        assertNotEquals(before, after, "同 size/同 mtime 内容覆盖必须改变瞬时数据指纹");
    }
}
