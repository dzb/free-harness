package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.strategy.StockScore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class StrategyScreenAbilityTest {

    private static ToolDef tool(StrategyScreenAbility a) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("screen_strategy")).findFirst().orElseThrow();
    }

    @Test
    void degradesWhenBatchServiceUnavailable() throws Exception {
        var a = new StrategyScreenAbility(null);
        assertTrue(a.autoAllowHeavy("screen_strategy", true), "本地只读评分筛选不再逐次审批");
        String out = String.valueOf(tool(a).execute(
            JsonUtils.parseObject("{\"strategy\":\"momentum\"}")));
        assertTrue(out.contains("不可用"), out);
    }

    @Test
    void autoSelectsLatestAvailableScoreDateAndKeepsCoverage(@TempDir Path root) throws Exception {
        Path dir = root.resolve("outputs/batch/2026-12-06");
        Files.createDirectories(dir);
        var score = new StockScore("600519", "贵州茅台", "白酒",
            70, 60, 50, 50, 55, 72.1, 51, 40, 10, 66,
            0, Map.of(), Map.of("momentum", 0.8), Map.of("momentum", java.util.List.of()),
            Map.of("momentum", Map.of("MOMENTUM", 10.0)));
        Files.writeString(dir.resolve("scores_momentum.jsonl"),
            JsonUtils.toJson(score.toJson()) + "\n");
        var svc = new BatchDiagnosisService(root, null, null);
        var a = new StrategyScreenAbility(svc);
        assertEquals("2026-12-06", svc.latestScoreDate("momentum").orElseThrow().toString());
        String out = String.valueOf(tool(a).execute(
            JsonUtils.parseObject("{\"strategy\":\"momentum\",\"minScore\":60}")));
        assertTrue(out.contains("600519"), out);
        assertTrue(out.contains("coverage=80.0%"), out);
        assertTrue(out.contains("staleDays="), out);
    }
}
