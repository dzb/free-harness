package com.jujin.harness.strategy;

import com.jujin.harness.kernel.DataLayout;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** F4：板块领导力必须使用与个股相同的累计收益窗口。 */
class SectorHeatServiceTest {

    @TempDir
    Path tmp;

    private Path sectorDir;
    private Path infoFile;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("harness.home", tmp.toString());
        // cacheDir 在 DATA_DIR 下（<DATA_DIR>/cache）
        System.setProperty("harness.data.dir", tmp.resolve("data").toString());
        sectorDir = Files.createDirectories(DataLayout.dataDir().resolve("cache/sectors"));
        infoFile = DataLayout.dataDir().resolve("cache/stock_info.jsonl");
    }

    @AfterEach
    void tearDown() {
        System.clearProperty("harness.home");
        System.clearProperty("harness.data.dir");
    }

    @Test
    void sameWindowReturnMatchesStockPath() throws Exception {
        writeTags("000001", List.of("测试板块"));
        var dates = dates(21);
        writeSector("测试板块", dates, 0.10);

        var service = new SectorHeatService();
        var detail = service.getStockSectorReturnDetail("000001", dates.get(0), dates.get(20));
        assertTrue(detail.available(), "完整窗口应可计算板块累计收益");
        assertEquals(detail.expectedDays(), detail.validDays());
        assertEquals("", detail.reason());
        var ret = service.getStockSectorReturn("000001", dates.get(0), dates.get(20));
        assertTrue(ret.isPresent());
        assertEquals(0.10, ret.getAsDouble(), 1e-9);

        // 个股与板块同路径 → 超额为 0 → 中性 50
        assertEquals(50.0, FactorEngine.leadershipIntensity(0.10, ret.getAsDouble()), 1e-9);
    }

    @Test
    void incompleteSectorHistoryIsMissingNotPartial() throws Exception {
        writeTags("000002", List.of("缺档板块"));
        var dates = dates(21);
        var missing = new ArrayList<>(dates);
        missing.remove(10); // 中间缺一天
        writeSector("缺档板块", missing, 0.10);

        var service = new SectorHeatService();
        var detail = service.getStockSectorReturnDetail("000002", dates.get(0), dates.get(20));
        assertFalse(detail.available());
        assertEquals("missing_sector_days", detail.reason());
        assertTrue(detail.validDays() < detail.expectedDays());
        assertEquals(1, detail.missingDays().size());
        assertTrue(service.getStockSectorReturn("000002", dates.get(0), dates.get(20)).isEmpty(),
            "窗口内有缺档时不得用剩余天数拼累计收益");
    }

    @Test
    void multipleTagsUseACompleteMatchingSeries() throws Exception {
        writeTags("000003", List.of("缺档标签", "完整标签"));
        var dates = dates(21);
        var missing = new ArrayList<>(dates);
        missing.remove(5);
        writeMultiSector(dates, missing, "完整标签");

        var ret = new SectorHeatService().getStockSectorReturn(
            "000003", dates.get(0), dates.get(20));
        assertTrue(ret.isPresent(), "有完整匹配标签时应能计算");
        assertEquals(0.10, ret.getAsDouble(), 1e-9);
    }

    @Test
    void effectiveFromParsesIsoInstantInShanghaiZoneAndPlainDate() {
        assertEquals(LocalDate.of(2025, 1, 1),
            SectorHeatService.parseEffectiveFrom("2024-12-31T17:00:00Z"));
        assertEquals(LocalDate.of(2025, 1, 2),
            SectorHeatService.parseEffectiveFrom("2024-12-31T17:00:00Z").plusDays(1));
        assertEquals(LocalDate.of(2024, 12, 31),
            SectorHeatService.parseEffectiveFrom("2024-12-31T12:00:00Z"));
        assertEquals(LocalDate.of(2025, 1, 1),
            SectorHeatService.parseEffectiveFrom("2025-01-01"));
    }

    @Test
    void historyLoadRetriesAfterFileAppears() throws Exception {
        var service = new SectorHeatService();
        LocalDate asOf = LocalDate.of(2025, 6, 1);
        assertTrue(service.getConceptTags("000009", asOf).isEmpty());
        Path historyFile = DataLayout.cacheDir().resolve("stock_info_history.jsonl");
        Files.createDirectories(historyFile.getParent());
        Files.writeString(historyFile,
            "{\"code\":\"000009\",\"effectiveFrom\":\"2024-12-31T17:00:00Z\","
                + "\"conceptTags\":[\"时区板块\"]}\n");
        var tags = service.getConceptTags("000009", asOf);
        assertEquals(List.of("时区板块"), tags, "历史文件出现后应可重试加载");
        assertTrue(service.getConceptTags("000009", LocalDate.of(2024, 12, 31)).isEmpty(),
            "上海时区 2025-01-01 生效前不可见（修复 00:00-08:00 提前可见）");
    }

    private void writeTags(String code, List<String> tags) throws Exception {
        Files.createDirectories(infoFile.getParent());
        var arr = tags.stream().map(t -> "\"" + t + "\"").toList();
        String json = "{\"code\":\"" + code + "\",\"conceptTags\":["
            + String.join(",", arr) + "]}";
        Files.writeString(infoFile, json + "\n");
        // P1-4：历史 asOf 查询必须命中 conceptTagHistory（不再回退当前 cache）
        Path hist = infoFile.resolveSibling("stock_info_history.jsonl");
        String line = "{\"code\":\"" + code + "\",\"industry\":\"\",\"conceptTags\":["
            + String.join(",", arr) + "],\"effectiveFrom\":\"2020-01-01T00:00:00Z\"}\n";
        if (Files.exists(hist)) Files.writeString(hist,
            Files.readString(hist) + line, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING);
        else Files.writeString(hist, line);
    }

    @Test
    void historicalAsOfWithoutConceptHistoryDoesNotFallbackCurrent() throws Exception {
        Files.createDirectories(infoFile.getParent());
        Files.writeString(infoFile,
            "{\"code\":\"000099\",\"conceptTags\":[\"当前新板块\"]}\n");
        var service = new SectorHeatService();
        assertEquals(List.of(), service.getConceptTags("000099",
            LocalDate.of(2025, 1, 10)), "历史 asOf 无 conceptTagHistory 不得回退当前 cache");
        assertEquals(List.of("当前新板块"), service.getConceptTags("000099"),
            "asOf=null 保持当前行为");
    }

    @Test
    void conceptTagsFollowEffectiveFromHistory() throws Exception {
        writeTags("000004", List.of("新板块"));
        var hist = infoFile.resolveSibling("stock_info_history.jsonl");
        Files.writeString(hist,
            "{\"code\":\"000004\",\"industry\":\"旧行业\","
            + "\"conceptTags\":[\"旧板块\"],\"effectiveFrom\":\"2024-12-01T00:00:00Z\"}\n"
            + "{\"code\":\"000004\",\"industry\":\"新行业\","
            + "\"conceptTags\":[\"新板块\"],\"effectiveFrom\":\"2025-01-15T00:00:00Z\"}\n");
        var service = new SectorHeatService();
        assertEquals(List.of("旧板块"),
            service.getConceptTags("000004", LocalDate.of(2025, 1, 10)));
        assertEquals(List.of("新板块"),
            service.getConceptTags("000004", LocalDate.of(2025, 1, 20)));
    }

    private void writeSector(String name, List<LocalDate> dates, double total) throws Exception {
        double daily = Math.pow(1 + total, 1.0 / (dates.size() - 1)) - 1;
        var lines = new ArrayList<String>();
        for (var d : dates) {
            lines.add("{\"date\":\"" + d + "\",\"snapshot\":[{\"name\":\"" + name
                + "\",\"changePct\":" + daily * 100 + ",\"stockCount\":10}]}");
        }
        Files.write(sectorDir.resolve("eastmoney_concept.jsonl"), lines);
    }

    private void writeMultiSector(List<LocalDate> dates, List<LocalDate> missing,
                                  String completeName) throws Exception {
        double daily = Math.pow(1.10, 1.0 / (dates.size() - 1)) - 1;
        var lines = new ArrayList<String>();
        for (var d : dates) {
            var entries = new ArrayList<String>();
            if (!missing.contains(d)) {
                entries.add("{\"name\":\"缺档标签\",\"changePct\":" + daily * 100 + ",\"stockCount\":10}");
            }
            entries.add("{\"name\":\"" + completeName + "\",\"changePct\":" + daily * 100 + ",\"stockCount\":10}");
            lines.add("{\"date\":\"" + d + "\",\"snapshot\":[" + String.join(",", entries) + "]}");
        }
        Files.write(sectorDir.resolve("eastmoney_concept.jsonl"), lines);
    }

    @Test
    void dbModeUsesStockEnrichmentAndClassificationHistory() throws Exception {
        var db = com.jujin.freeway.db.Database.create(com.jujin.freeway.db.PoolConfig.defaults(
            "jdbc:sqlite:" + tmp.resolve("sector-heat.db") + "?busy_timeout=10000", "sa", ""));
        try {
            var history = new com.jujin.harness.market.store.IndustryHistoryStore(db);
            var enrichment = new com.jujin.harness.market.store.StockEnrichmentStore(db);
            enrichment.upsert("600519", com.jujin.harness.market.Market.CN, "白酒",
                List.of("当前概念"), java.time.Instant.now());
            history.record("600519", "白酒", List.of("老板块"),
                LocalDate.of(2024, 1, 2));
            history.record("600519", "食品饮料", List.of("新板块"),
                LocalDate.of(2025, 6, 3));

            var service = new SectorHeatService(enrichment, history);
            assertEquals(List.of("当前概念"), service.getConceptTags("600519"));
            assertEquals(List.of("老板块"),
                service.getConceptTags("600519", LocalDate.of(2024, 12, 31)));
            assertEquals(List.of("新板块"),
                service.getConceptTags("600519", LocalDate.of(2025, 6, 3)));
            assertTrue(service.getConceptTags("600519", LocalDate.of(2023, 12, 31)).isEmpty());
            assertTrue(service.getConceptTags("000001", LocalDate.of(2025, 6, 3)).isEmpty());

            String fp1 = service.taxonomyFingerprint(LocalDate.of(2025, 6, 3));
            enrichment.upsert("600519", com.jujin.harness.market.Market.CN, "白酒",
                List.of("当前概念", "新增"), java.time.Instant.now());
            var service2 = new SectorHeatService(enrichment, history);
            assertNotEquals(fp1, service2.taxonomyFingerprint(LocalDate.of(2025, 6, 3)));
        } finally {
            db.close();
        }
    }

    private static List<LocalDate> dates(int n) {
        var out = new ArrayList<LocalDate>();
        var d = LocalDate.of(2025, 1, 2);
        while (out.size() < n) {
            if (com.jujin.harness.market.TradingCalendar.isTradingDay(
                    d, com.jujin.harness.market.Market.CN)) {
                out.add(d);
            }
            d = d.plusDays(1);
        }
        return out;
    }
}
