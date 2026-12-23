package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StockScoreCodecTest {
    private static final StockScore SAMPLE = new StockScore("600519", "贵州茅台", "白酒",
        11, 22, 33, 44, 55, 66, 77, 88, 90, 99, 100,
        Map.of(Factor.PE, 12.5), Map.of("momentum", 0.9),
        Map.of("momentum", List.of("ROE")), Map.of("momentum", Map.of("PE", 1.0)));

    @Test
    void strictJsonRoundTripPreservesAllFields() {
        var obj = JsonUtils.parseObject(JsonUtils.toJson(SAMPLE.toJson()));
        var copy = StockScoreCodec.fromJson(obj, true);
        assertEquals(SAMPLE, copy);
    }

    @Test
    void strictDecodeRejectsMissingOrNonFiniteCoreScore() {
        Map<String, Object> raw = new LinkedHashMap<>(SAMPLE.toJson());
        raw.remove("momentumScore");
        assertThrows(IllegalArgumentException.class,
            () -> StockScoreCodec.fromJson(JsonUtils.parseObject(JsonUtils.toJson(raw)), true));
        var bad = new LinkedHashMap<>(SAMPLE.toJson());
        bad.put("momentumScore", "oops");
        assertThrows(IllegalArgumentException.class,
            () -> StockScoreCodec.fromJson(JsonUtils.parseObject(JsonUtils.toJson(bad)), true));
    }

    @Test
    void unknownScoringProfileFailsStrictPaths() {
        assertThrows(IllegalArgumentException.class, () -> ScoringProfile.require("unknown-profile"));
        assertThrows(IllegalArgumentException.class, () -> SAMPLE.compositeFor("unknown-profile"));
        assertEquals(66.0, SAMPLE.compositeFor("momentum"), 1e-9);
        assertEquals(99.0, SAMPLE.compositeFor("aigu2"), 1e-9,
            "aigu2 is an alias of the AIGU scoring profile");
    }
}
