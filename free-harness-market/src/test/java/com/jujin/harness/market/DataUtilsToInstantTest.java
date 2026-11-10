package com.jujin.harness.market;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * DataUtils.toInstant 健壮转换 — H2 TIMESTAMP 各种 JDBC 原始类型/字符串形态。
 */
class DataUtilsToInstantTest {

    @Test
    void handlesJdbcTypes() {
        var ts = java.sql.Timestamp.valueOf("2026-08-11 10:30:00.0");
        assertEquals(ts.toInstant(), DataUtils.toInstant(ts).orElseThrow());

        var ldt = LocalDateTime.of(2026, 8, 11, 10, 30);
        assertEquals(ldt.atZone(ZoneId.systemDefault()).toInstant(),
            DataUtils.toInstant(ldt).orElseThrow());

        var odt = ldt.atZone(ZoneId.of("UTC")).toOffsetDateTime();
        assertEquals(odt.toInstant(), DataUtils.toInstant(odt).orElseThrow());

        var instant = Instant.parse("2026-08-11T10:30:00Z");
        assertEquals(instant, DataUtils.toInstant(instant).orElseThrow());

        var localDate = java.time.LocalDate.of(2026, 8, 11);
        assertEquals(localDate.atStartOfDay(ZoneId.systemDefault()).toInstant(),
            DataUtils.toInstant(localDate).orElseThrow());
    }

    @Test
    void handlesStringShapes() {
        // JDBC 风格 "2026-08-11 10:30:00.789"（空格 + 毫秒）
        var expected = LocalDateTime.of(2026, 8, 11, 10, 30, 0, 789_000_000)
            .atZone(ZoneId.systemDefault()).toInstant();
        assertEquals(expected, DataUtils.toInstant("2026-08-11 10:30:00.789").orElseThrow());

        // ISO 带偏移
        assertEquals(Instant.parse("2026-08-11T10:30:00Z"),
            DataUtils.toInstant("2026-08-11T10:30:00Z").orElseThrow());

        // 纯日期字符串无时间分量 → 无法解析
        assertTrue(DataUtils.toInstant("2026-08-11").isEmpty());
    }

    @Test
    void handlesNullAndGarbage() {
        assertTrue(DataUtils.toInstant(null).isEmpty());
        assertTrue(DataUtils.toInstant("").isEmpty());
        assertTrue(DataUtils.toInstant("not-a-date").isEmpty());
        assertTrue(DataUtils.toInstant(12345).isEmpty());
    }

    @Test
    void isoInstantRoundTripMatchesFormatter() {
        String s = "2026-08-11T10:30:00.123Z";
        assertEquals(Instant.parse(s), DataUtils.toInstant(s).orElseThrow());
        // 格式一致性：H2 DEFAULT CURRENT_TIMESTAMP 写出的值也能解析
        String jdbc = java.sql.Timestamp.from(Instant.parse(s)).toString();
        assertTrue(DataUtils.toInstant(jdbc).isPresent(), "JDBC Timestamp.toString() 应可解析: " + jdbc);
    }
}
