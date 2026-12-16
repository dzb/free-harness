package com.jujin.harness.strategy.spec;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.score.CustomProfilePin;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * StrategySpec 注册表（E6）：strategies/{id}.json（0600 原子写）；校验 baseStrategy/画像/params/
 * strategyParams；同步 dsl usage（strategy / strategy:<id>）；resolveBacktestParams 生成回测入参。
 */
public final class StrategyRegistry {

    public record Result(boolean ok, StrategySpec spec, String code, String message) {
        public static Result ok(StrategySpec s) { return new Result(true, s, null, null); }
        public static Result error(String code, String message) {
            return new Result(false, null, code, message);
        }
    }

    /** strategyParams 白名单（回测可运行参数；受控键 strategy/profileId/profileFingerprint/params/strategySpecId 除外）。 */
    public static final Set<String> STRATEGY_PARAM_KEYS = Set.of(
        "start", "end", "capital", "warmupDays", "maxDrawdown",
        "trailingStop", "reentryConfirmDays", "bearExitConfirmDays",
        "heldDailyScoring", "weeklyTrendConfirm",
        "baseLots", "addProfit", "addInterval", "addMax", "firstAddPct",
        "stopLoss", "trailing", "trailingExit", "fullExitBelow", "wideStop");

    private final Path root;
    private final com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins;
    private final CustomScoringProfileStore profiles;
    private final FactorDslRegistry dslRegistry;
    private final Object lock = new Object();

    public StrategyRegistry() {
        this(DataLayout.strategiesDir(), null, null, null);
    }

    public StrategyRegistry(Path root,
                            com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins,
                            CustomScoringProfileStore profiles,
                            FactorDslRegistry dslRegistry) {
        this.root = root;
        this.plugins = plugins;
        this.profiles = profiles;
        this.dslRegistry = dslRegistry;
    }

    private Path fileOf(String id) { return root.resolve(id + ".json"); }

    public Result create(StrategySpec input) {
        synchronized (lock) {
            var checked = validate(input, null);
            if (!checked.ok()) return checked;
            var spec = checked.spec();
            Path file = fileOf(spec.id());
            if (Files.exists(file)) {
                return Result.error("CONFLICT", "策略 id 已存在: " + spec.id());
            }
            try {
                Files.createDirectories(root);
                try {
                    Files.createFile(file);
                } catch (java.nio.file.FileAlreadyExistsException dup) {
                    return Result.error("CONFLICT", "策略 id 已存在: " + spec.id());
                }
                AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(spec.toJson()) + "\n");
            } catch (IOException e) {
                try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
            }
            try {
                syncUsage(spec);
            } catch (RuntimeException e) {
                try { Files.deleteIfExists(file); } catch (IOException ignored) { }
                return Result.error("STORE_ERROR", "策略引用登记失败，已回滚: " + e.getMessage());
            }
            return Result.ok(spec);
        }
    }

    public Result update(String id, StrategySpec input) {
        synchronized (lock) {
            if (input == null) return Result.error("INVALID_ARGUMENT", "spec 不能为空");
            if (!id.equals(input.id())) {
                return Result.error("INVALID_ARGUMENT", "body id 与路径不一致: "
                    + input.id() + " vs " + id);
            }
            var existing = get(id);
            if (existing == null) return Result.error("NOT_FOUND", "策略不存在: " + id);
            var checked = validate(input, existing.createdAt());
            if (!checked.ok()) return checked;
            var spec = checked.spec();
            Path file = fileOf(id);
            String oldContent;
            try {
                oldContent = Files.readString(file, StandardCharsets.UTF_8);
                AtomicWrite.writePrivate(file, JsonUtils.toPrettyJson(spec.toJson()) + "\n");
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "策略写入失败: " + e.getMessage());
            }
            try {
                syncUsage(spec);
            } catch (RuntimeException e) {
                try { AtomicWrite.writePrivate(file, oldContent); } catch (IOException ignored) { }
                return Result.error("STORE_ERROR", "策略引用登记失败，已回滚: " + e.getMessage());
            }
            return Result.ok(spec);
        }
    }

    public StrategySpec get(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{1,63}")) return null;
        Path file = fileOf(id);
        if (!Files.isRegularFile(file)) return null;
        try {
            var o = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            if (o == null) return null;
            var spec = StrategySpec.fromMap(o.toMap());
            if (spec == null || !id.equals(spec.id())) return null;
            StrategySpec.validateShape(spec);
            return spec;
        } catch (Exception e) {
            return null;
        }
    }

    public List<StrategySpec> list() {
        if (!Files.isDirectory(root)) return List.of();
        var out = new ArrayList<StrategySpec>();
        try (var files = Files.list(root)) {
            for (Path f : files.toList()) {
                String n = f.getFileName().toString();
                if (!n.endsWith(".json")) continue;
                var spec = get(n.substring(0, n.length() - 5));
                if (spec != null) out.add(spec);
            }
        } catch (IOException e) {
            return List.of();
        }
        out.sort(java.util.Comparator.comparing(StrategySpec::id));
        return out;
    }

    public Result delete(String id) {
        synchronized (lock) {
            var existing = get(id);
            if (existing == null) return Result.error("NOT_FOUND", "策略不存在: " + id);
            Path file = fileOf(id);
            String oldContent;
            try {
                oldContent = Files.readString(file, StandardCharsets.UTF_8);
                Files.deleteIfExists(file);
            } catch (IOException e) {
                return Result.error("STORE_ERROR", "策略删除失败: " + e.getMessage());
            }
            try {
                if (dslRegistry != null) {
                    dslRegistry.recordUsage("strategy", "strategy:" + id, List.of(), true);
                }
            } catch (RuntimeException e) {
                try { AtomicWrite.writePrivate(file, oldContent); } catch (IOException ignored) { }
                return Result.error("STORE_ERROR", "策略引用清除失败，已回滚: " + e.getMessage());
            }
            return Result.ok(existing);
        }
    }

    /**
     * 解析回测入参：strategy=baseStrategy；有画像时带 profileId/profileFingerprint/params（副本）；
     * spec.strategyParams 先摊平再叠加 overrides；strategy/profileId/profileFingerprint/params
     * 禁止覆盖（IAE）；未知策略 IAE。
     */
    public Map<String, Object> resolveBacktestParams(String id, Map<String, Object> overrides) {
        var spec = get(id);
        if (spec == null) throw new IllegalArgumentException("策略不存在: " + id);
        if (overrides != null) {
            for (String forbidden : List.of("strategy", "profileId", "profileFingerprint", "params")) {
                if (overrides.containsKey(forbidden)) {
                    throw new IllegalArgumentException("策略覆盖参数冲突: " + forbidden
                        + " 由 StrategySpec 管理，不允许覆盖");
                }
            }
        }
        var out = new LinkedHashMap<String, Object>();
        out.putAll(spec.strategyParams());
        if (overrides != null) {
            for (var e : overrides.entrySet()) {
                if ("strategySpecId".equals(e.getKey())) continue;
                out.put(e.getKey(), e.getValue());
            }
        }
        out.put("strategy", spec.baseStrategy());
        if (spec.profileId() != null) {
            out.put("profileId", spec.profileId());
            out.put("profileFingerprint", spec.profileFingerprint());
            out.put("params", deepMutableCopy(spec.params()));
        }
        return out;
    }

    private static Object deepMutableCopy(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), deepMutableCopy(e.getValue()));
            return out;
        }
        if (v instanceof Iterable<?> it) {
            var list = new ArrayList<Object>();
            for (Object o : it) list.add(deepMutableCopy(o));
            return list;
        }
        return v;
    }

    /** 形状 + plugins 精确 baseStrategy + 画像/pin/params/fingerprint 校验；返回规范化 spec。 */
    private Result validate(StrategySpec input, Long preserveCreatedAt) {
        try {
            StrategySpec.validateShape(input);
        } catch (IllegalArgumentException e) {
            return Result.error("INVALID_ARGUMENT", e.getMessage());
        }
        if (plugins == null) {
            return Result.error("INVALID_ARGUMENT", "策略插件注册表未配置");
        }
        List<String> pluginIds;
        try {
            pluginIds = plugins.all().stream()
                .map(com.jujin.harness.backtest.plugin.StrategyPlugin::id).toList();
        } catch (RuntimeException e) {
            return Result.error("INVALID_ARGUMENT", "策略插件不可用: " + e.getMessage());
        }
        if (!pluginIds.contains(input.baseStrategy())) {
            return Result.error("INVALID_ARGUMENT", "未知 baseStrategy: " + input.baseStrategy());
        }
        String profileId = input.profileId();
        String normalizedFp = null;
        if (profileId == null) {
            if (input.params() != null && !input.params().isEmpty()) {
                return Result.error("INVALID_ARGUMENT", "无 profileId 时 params 必须为空");
            }
            if (input.profileFingerprint() != null) {
                return Result.error("INVALID_ARGUMENT", "无 profileId 时 profileFingerprint 必须为 null");
            }
        } else {
            if (profiles == null) {
                return Result.error("INVALID_ARGUMENT", "画像存储未配置");
            }
            var profile = profiles.get(profileId);
            if (profile == null) {
                return Result.error("INVALID_ARGUMENT", "画像不存在: " + profileId);
            }
            if (dslRegistry == null) {
                return Result.error("INVALID_ARGUMENT", "因子注册表未配置");
            }
            CustomProfilePin pin;
            try {
                pin = CustomProfilePin.of(profile, dslRegistry, input.params());
            } catch (IllegalArgumentException e) {
                return Result.error("INVALID_ARGUMENT", e.getMessage());
            }
            String actual = pin.fingerprint();
            if (input.profileFingerprint() != null && !input.profileFingerprint().equals(actual)) {
                return Result.error("INVALID_ARGUMENT", "画像指纹不匹配: 期望 "
                    + input.profileFingerprint() + "，当前 " + actual);
            }
            normalizedFp = actual;
        }
        long now = System.currentTimeMillis();
        long created = preserveCreatedAt != null ? preserveCreatedAt : now;
        var normalized = new StrategySpec(input.id(), input.name(), input.description(),
            input.baseStrategy(), profileId, normalizedFp, input.params(),
            input.strategyParams(), input.tags(), created, now);
        return Result.ok(normalized);
    }

    private void syncUsage(StrategySpec spec) {
        if (dslRegistry == null) return;
        var refs = new ArrayList<String>();
        if (spec.profileId() != null && profiles != null) {
            var profile = profiles.get(spec.profileId());
            if (profile != null && profile.weights() != null) {
                for (String k : profile.weights().keySet()) {
                    if (k != null && k.startsWith("custom:")) refs.add(k);
                }
            }
        }
        java.util.Collections.sort(refs);
        dslRegistry.recordUsage("strategy", "strategy:" + spec.id(), refs, true);
    }
}
