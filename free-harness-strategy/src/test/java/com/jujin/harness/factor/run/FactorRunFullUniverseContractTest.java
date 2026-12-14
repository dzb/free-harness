package com.jujin.harness.factor.run;

import com.jujin.harness.factor.dsl.FactorDataProvider;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5a 全市场分批运行契约（预期红）：501 codes × 300 交易日不得按 500/250 拒绝，
 * 最终 COMPLETED，values/valuesOf 覆盖全量 codes/dates，status.dates=300。
 */
class FactorRunFullUniverseContractTest {

    @TempDir
    Path dir;

    private static final String REF = "custom:full@1";
    private static final String SRC = "factor full { value: close; }";
    private static final int CODES = 501;
    private static final int DATES = 300;

    private static final List<String> CODES_LIST =
        java.util.stream.IntStream.range(0, CODES).mapToObj(i -> "c" + i).toList();
    private static final List<String> DATES_LIST = dates();

    private static List<String> dates() {
        var start = LocalDate.parse("2025-01-01");
        var out = new ArrayList<String>();
        for (int i = 0; i < DATES; i++) out.add(start.plusDays(i).toString());
        return List.copyOf(out);
    }

    private static final class Fake implements FactorDataProvider {
        @Override public List<String> tradingDates(String start, String end) {
            return DATES_LIST;
        }
        @Override public List<String> universeCodes(int limit) {
            return CODES_LIST;
        }
        @Override public Double value(String code, String date, String field) {
            return "close".equals(field) ? (double) CODES_LIST.indexOf(code) : null;
        }
        @Override public String category(String code, String date, String field) { return null; }
        @Override public List<Double> series(String code, String date, String field, int n) {
            return List.of();
        }
    }

    private FactorDslRegistry registry() {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(r.createDraft("full", "full", "", SRC, List.of(), "u").ok());
        assertTrue(r.markValidated("full", 1, "val").ok());
        return r;
    }

    @Test
    void fullUniverseRunCompletesWithoutLimitRejection() {
        var svc = new DefaultFactorRunService(registry(), new Fake(), dir.resolve("values"));
        String runId;
        try {
            runId = svc.submit(new FactorRunRequest(REF, DATES_LIST.get(0),
                DATES_LIST.get(DATES - 1), "CN", Map.of(), List.of()));
        } catch (IllegalArgumentException e) {
            fail("不得因 codes>500/dates>250 拒绝提交: " + e.getMessage());
            return;
        }

        FactorRunStatus status = awaitTerminal(svc, runId);
        assertEquals(FactorRunState.COMPLETED, status.state(),
            "全市场分批运行应完成: " + status);
        assertEquals(DATES, status.dates());
        assertTrue(status.rows() > 0);
        assertEquals(1.0, status.progress());

        for (String date : List.of(DATES_LIST.get(0), DATES_LIST.get(DATES / 2),
                DATES_LIST.get(DATES - 1))) {
            var byRef = svc.values(REF, date);
            assertEquals(CODES, byRef.size(), "values 应覆盖全部 codes @" + date);
            assertEquals(0.0, byRef.get("c0"));
            assertEquals(100.0, byRef.get("c" + (CODES - 1)),
                "默认 normalize=rank 输出 0–100，最高 rank 应为 100");
            var byRun = svc.valuesOf(runId, date);
            assertEquals(byRef, byRun, "valuesOf 应与 values 同截面 @" + date);
        }
        for (String date : DATES_LIST) {
            assertEquals(CODES, svc.valuesOf(runId, date).size(),
                "每个交易日都必须有全量截面: " + date);
        }
    }

    private static FactorRunStatus awaitTerminal(FactorRunService svc, String runId) {
        long end = System.currentTimeMillis() + 120_000;
        FactorRunStatus last = null;
        while (System.currentTimeMillis() < end) {
            last = svc.status(runId);
            assertNotNull(last);
            if (last.state() == FactorRunState.COMPLETED
                || last.state() == FactorRunState.FAILED
                || last.state() == FactorRunState.CANCELLED) return last;
            try { Thread.sleep(20); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); break;
            }
        }
        fail("全市场运行未在超时内结束: " + last);
        return last;
    }
}
