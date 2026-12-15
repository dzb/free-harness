package com.jujin.harness.factor.dsl;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * DSL 参数校验/转换单一真源（factor_run 与自定义画像回测共用）。
 * 报错文案与 {@code DefaultFactorRunService} 原 convertParams 保持一致。
 */
public final class FactorDslParams {

    private FactorDslParams() {}

    /** 解析 artifact 源码并校验，再按声明类型/范围/窗口实际值转换覆盖参数；非法抛 IAE。 */
    public static Map<String, Double> validate(DslArtifact artifact,
                                               Map<String, Object> overrides) {
        if (artifact == null) throw new IllegalArgumentException("因子 artifact 不能为空");
        String source = artifact.source();
        if (source == null || source.isBlank()) {
            throw new IllegalArgumentException("因子源码为空: " + artifact.id());
        }
        FactorAst.ParsedFactor parsed;
        try {
            parsed = FactorDslParser.parse(source);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("因子源码解析失败: " + e.getMessage(), e);
        }
        var report = FactorDslChecker.check(parsed);
        if (!report.ok()) {
            String msg = report.errors().isEmpty() ? "因子校验失败"
                : report.errors().get(0).message();
            throw new IllegalArgumentException("因子校验失败: " + msg);
        }
        return convert(parsed, report.windowParams(), overrides);
    }

    /** 参数按声明类型/范围/窗口实际值校验；非法抛 IllegalArgumentException。 */
    public static Map<String, Double> convert(FactorAst.ParsedFactor f,
                                              List<String> windowParams,
                                              Map<String, Object> overrides) {
        var declared = new HashSet<String>();
        for (var p : f.params()) declared.add(p.name());
        if (overrides != null) {
            for (var k : overrides.keySet()) {
                if (!declared.contains(k)) {
                    throw new IllegalArgumentException("未知参数: " + k);
                }
            }
        }
        var out = new LinkedHashMap<String, Double>();
        for (var p : f.params()) {
            Object raw = overrides != null && overrides.containsKey(p.name())
                ? overrides.get(p.name()) : p.defaultValue();
            Double v;
            if (p.type().equals("bool")) {
                if (raw instanceof Boolean b) v = b ? 1.0 : 0.0;
                else if (raw instanceof Number n) {
                    double d = n.doubleValue();
                    if (!Double.isFinite(d)) {
                        throw new IllegalArgumentException("参数 $" + p.name() + " 必须为有限数");
                    }
                    v = d == 0 ? 0.0 : 1.0;
                } else if (raw == null) v = 0.0;
                else throw new IllegalArgumentException("参数类型不兼容: " + p.name());
            } else {
                if (raw instanceof Number n) v = n.doubleValue();
                else if (raw == null) throw new IllegalArgumentException("缺少参数: " + p.name());
                else throw new IllegalArgumentException("参数类型不兼容: " + p.name());
            }
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("参数 $" + p.name() + " 必须为有限数");
            }
            if (p.hasRange() && (v < p.min() || v > p.max())) {
                throw new IllegalArgumentException("参数 $" + p.name() + " 超出范围");
            }
            if (p.type().equals("int") && v != Math.rint(v)) {
                throw new IllegalArgumentException("参数 $" + p.name() + " 必须是整数");
            }
            if (windowParams.contains(p.name()) && (v < 1 || v > 250)) {
                throw new IllegalArgumentException("窗口参数 $" + p.name() + " 需在 1..250");
            }
            out.put(p.name(), v);
        }
        return out;
    }
}
