package com.jujin.harness.strategy;

import com.jujin.harness.market.store.FinDataEntity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchFactorPipelineTest {

    private static FinDataEntity disclosure(String publish, String eps) {
        return new FinDataEntity("600519", LocalDate.of(2024, 3, 31),
            LocalDate.parse(publish), null, null, null, new BigDecimal(eps), null,
            null, null, null, null, null, null, null, null, null);
    }

    @Test
    void historyLinesSelectsLastVisibleVersionPerQuarter() {
        // SQL 顺序：report_date 降序，visible_date 降序（新版在前）
        var rows = List.of(disclosure("2024-08-20", "2"), disclosure("2024-04-20", "1"));

        var may = BatchFactorPipeline.historyLines(rows, LocalDate.of(2024, 5, 1), 90);
        assertTrue(may.stream().anyMatch(s -> s.contains("\"eps\":1")),
            "5 月应看到 4 月原披露版本: " + may);
        assertFalse(may.stream().anyMatch(s -> s.contains("\"eps\":2")),
            "5 月不能看到 8 月更正版本: " + may);

        var september = BatchFactorPipeline.historyLines(rows, LocalDate.of(2024, 9, 1), 90);
        assertTrue(september.stream().anyMatch(s -> s.contains("\"eps\":2")),
            "9 月应看到 8 月更正版本: " + september);
    }
}
