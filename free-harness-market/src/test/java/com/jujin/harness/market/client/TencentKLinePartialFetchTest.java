package com.jujin.harness.market.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 分页不完整回归：服务端在同一页反复返回同一段（无进展）时，绝不能把半截
 * 历史当完整结果返回给 replace 路径。
 */
class TencentKLinePartialFetchTest {

    private final TencentKLineClient client = new TencentKLineClient();

    @AfterEach
    void reset() {
        client.setHostCallForTests(null);
        TencentRateLimiter.INSTANCE.resetForTests();
    }

    @Test
    void noProgressPaginationThrowsPartialInsteadOfReturningHalfHistory() {
        String body = pageBody("sh600519", LocalDate.of(2023, 1, 1), TencentKLineClient.PAGE_SIZE);
        client.setHostCallForTests(url -> new TencentKLineClient.HostResponse(200, body));

        assertThrows(TencentKLineClient.PartialFetchException.class, () ->
            client.fetchDay("600519", LocalDate.of(2020, 1, 1), LocalDate.of(2024, 12, 31)));
    }

    private static String pageBody(String key, LocalDate start, int rows) {
        var sb = new StringBuilder("{\"data\":{\"").append(key).append("\":{\"day\":[");
        for (int i = 0; i < rows; i++) {
            if (i > 0) sb.append(',');
            String d = start.plusDays(i).toString();
            sb.append("[\"").append(d).append("\",\"10.0\",\"10.0\",\"10.0\",\"10.0\",\"100\"]");
        }
        return sb.append("]}}}").toString();
    }
}
