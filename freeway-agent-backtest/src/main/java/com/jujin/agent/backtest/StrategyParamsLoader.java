package com.jujin.agent.backtest;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * 策略参数加载器 — 回测与 paper 实盘共用的唯一参数来源。
 *
 * <p>闭环: calibrate → save(bestParams) → load() → 评分/交易/实盘都读它。
 *
 * <p>当前: 校准器尚未接入, {@link #load} 一律返回 {@link StrategyParams#defaultsFor}
 * (= 现状 hardcode 值, 回归保护)。校准器落盘后自动读回, 无需改调用点。
 */
public final class StrategyParamsLoader {

    private static final Path DIR = Path.of(
        System.getProperty("user.home"), ".freeway-agent",
        "diagnosis/calibration/params");

    private StrategyParamsLoader() {}

    /** 加载某风格的有效参数: 有校准用校准, 无则用内置默认(=现状行为)。 */
    public static StrategyParams load(String strategyId) {
        var f = file(strategyId);
        if (Files.exists(f)) {
            try {
                var p = parse(Files.readString(f));
                if (p != null) return p;
            } catch (Exception ignored) { /* fall through to default */ }
        }
        return StrategyParams.defaultsFor(strategyId);
    }

    /** 保存校准参数(自动覆盖)。 */
    public static void save(StrategyParams p) {
        try {
            Files.createDirectories(DIR);
            Files.writeString(file(p.strategyId()), JsonUtils.stringify(p.toJson()));
        } catch (IOException e) {
            throw new RuntimeException("Failed to save strategy params", e);
        }
    }

    /** 删除校准参数, 回退默认。 */
    public static void reset(String strategyId) {
        try { Files.deleteIfExists(file(strategyId)); } catch (IOException ignored) {}
    }

    // ═══════════════════════════════════════════════════════════════

    private static Path file(String strategyId) {
        return DIR.resolve(strategyId + ".json");
    }

    /** 解析(后续校准器接入后补全字段读取; 当前仅占位以支持落盘回读)。 */
    static StrategyParams parse(String json) {
        // TODO: 校准器接入后, 从 JSON 重建全字段 StrategyParams
        // 现阶段校准器未上线, save 产生文件但 load 仍走 default 以保回归安全
        return null;
    }
}
