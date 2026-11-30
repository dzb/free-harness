package com.jujin.harness.market.cache;
import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.ConsensusCache;
import com.jujin.harness.market.client.CninfoClient.Announcement;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * ConsensusCache / AnnouncementsCache 测试 — 精确行去重（重复回填不产生重复行）。
 */
class ConsensusAndAnnouncementsCacheTest {

    private static final LocalDate D1 = LocalDate.of(2026, 8, 5);

    @Test
    void consensusDedupOnRepeatBackfill(@TempDir Path dir) {
        var cache = new ConsensusCache(dir);
        try {
            var recs = List.of(
                new ConsensusCache.ConsensusRecord("2026", 12, 2.5, 20.0, 1.2),
                new ConsensusCache.ConsensusRecord("2027", 8, 3.1, 18.0, 1.0));

            cache.append("600519", D1, recs);
            cache.append("600519", D1, recs); // 重复回填
            cache.append("600519", D1, recs); // 再重复

            var all = cache.query("600519", LocalDate.of(2026, 8, 6));
            assertEquals(2, all.size(), "重复回填不应追加重复行");
        } finally {
            cache.close();
        }
    }

    @Test
    void consensusNewSnapshotAppends(@TempDir Path dir) {
        var cache = new ConsensusCache(dir);
        try {
            cache.append("600519", D1, List.of(new ConsensusCache.ConsensusRecord("2026", 12, 2.5, 20.0, 1.2)));
            cache.append("600519", D1.plusDays(1), List.of(new ConsensusCache.ConsensusRecord("2026", 15, 2.7, 19.0, 1.1)));
            var all = cache.query("600519", D1.plusDays(2));
            assertEquals(2, all.size(), "不同快照日期的更新应保留（时间序列语义）");
        } finally {
            cache.close();
        }
    }

    @Test
    void announcementRecordsKeepPublishDateAndPdf(@TempDir Path dir) {
        var cache = new AnnouncementsCache(dir);
        try {
            var anns = List.of(new Announcement("a1", "600519", "贵州茅台",
                "投资者关系活动记录表", "投资者关系活动", LocalDate.of(2026, 8, 5),
                "https://cninfo.example/ir1"));
            cache.append("600519", anns, D1.plusDays(1));
            var records = cache.queryRecords("600519", D1.plusDays(2));
            assertEquals(1, records.size());
            assertEquals(LocalDate.of(2026, 8, 5), records.get(0).publishDate());
            assertEquals("投资者关系活动记录表", records.get(0).title());
            assertEquals("https://cninfo.example/ir1", records.get(0).pdf());
        } finally {
            cache.close();
        }
    }

    @Test
    void announcementsDedupOnRepeatBackfill(@TempDir Path dir) {
        var cache = new AnnouncementsCache(dir);
        try {
            var anns = List.of(
                new Announcement("a1", "600519", "贵州茅台", "2026年半年度报告", "定期报告",
                    LocalDate.of(2026, 8, 5), "https://cninfo.example/1"),
                new Announcement("a2", "600519", "贵州茅台", "关于召开股东大会的通知", "股东大会",
                    LocalDate.of(2026, 8, 5), "https://cninfo.example/2"));

            cache.append("600519", anns, D1);
            cache.append("600519", anns, D1); // 重复回填

            var all = cache.query("600519", D1.plusDays(1));
            assertEquals(2, all.size(), "重复回填不应追加重复行");
        } finally {
            cache.close();
        }
    }
}
