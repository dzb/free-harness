package com.jujin.agent.strategy;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

/**
 * 校准权重持久化 — 校准后自动保存，评分/回测自动读取。
 *
 * <p>文件位置: {@code ~/.freeway-agent/diagnosis/calibration/weights/{strategy}.json}
 *
 * <h3>闭环流程</h3>
 * <pre>
 *   calibrate → save(bestWeights) → effective() → 下次评分自动用校准权重
 * </pre>
 *
 * 因子权重持久化 — 存储/加载/重置校准后的权重配置。
 * 用于 CLI 显示和策略诊断。
 */
public final class StrategyWeights {

    private static final Path DIR = Path.of(
        System.getProperty("user.home"), ".freeway-agent",
        "diagnosis/calibration/weights");

    private StrategyWeights() {}

    /** 校准记录。 */
    public record Calibration(
        String     strategyId,
        double[]   weights,           // [tech, fund, sent, flow]
        double     sharpe,
        LocalDate  calibratedAt,
        int        candidates         // 参与校准的候选权重数量
    ) {
        Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategyId", strategyId);
            var wList = new ArrayList<Double>();
            for (double w : weights) wList.add(w);
            m.put("weights", wList);
            m.put("sharpe", sharpe);
            m.put("calibratedAt", calibratedAt.toString());
            m.put("candidates", candidates);
            return m;
        }

        static Calibration fromJson(JsonObject obj) {
            String id = obj.getString("strategyId");
            var wArr = obj.getArray("weights");
            double[] w = new double[wArr.size()];
            for (int i = 0; i < wArr.size(); i++) {
                var d = wArr.getDouble(i);
                w[i] = d != null ? d : 0;
            }
            double sharpe = obj.getDouble("sharpe") != null ? obj.getDouble("sharpe") : 0;
            var dateStr = obj.getString("calibratedAt");
            LocalDate date = dateStr != null ? LocalDate.parse(dateStr) : LocalDate.now();
            int candidates = obj.getInt("candidates") != null ? obj.getInt("candidates") : 0;
            return new Calibration(id, w, sharpe, date, candidates);
        }
    }

    /** 保存校准结果（自动覆盖）。 */
    public static void save(Calibration cal) {
        try {
            Files.createDirectories(DIR);
            Files.writeString(file(cal.strategyId()),
                JsonUtils.stringify(cal.toJson()));
        } catch (IOException e) {
            throw new RuntimeException("Failed to save calibration weights", e);
        }
    }

    /** 加载某策略的校准权重。 */
    public static Optional<Calibration> load(String strategyId) {
        var f = file(strategyId);
        if (!Files.exists(f)) return Optional.empty();
        try {
            return Optional.of(Calibration.fromJson(
                JsonUtils.parseObject(Files.readString(f))));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /** 删除某策略的校准权重（回退到内置默认值）。 */
    public static void reset(String strategyId) {
        try {
            Files.deleteIfExists(file(strategyId));
        } catch (IOException ignored) {}
    }

    /** 获取策略的有效权重：有校准权重用校准的，没有用内置默认。 */
    public static double[] effective(StrategyDef def) {
        return load(def.id())
            .map(Calibration::weights)
            .orElseGet(def::weights);
    }

    private static Path file(String strategyId) {
        return DIR.resolve(strategyId + ".json");
    }
}
