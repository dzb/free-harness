package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolErrorKind;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.dsl.FactorDslValidationService;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子实验室（E1）：factor_create / factor_validate / factor_get / factor_list。
 *
 * <p>create 只解析+静态校验+存 draft（不读行情）；validate 在样本数据上求值并返回
 * 覆盖率/分布；get/list 只读。DSL 只在宿主白名单 AST 内求值。
 */
public final class FactorLabAbility implements Ability {

    private final FactorDslRegistry registry;
    private final FactorDslValidationService validation;

    @com.jujin.freeway.ioc.annotation.Inject
    public FactorLabAbility(FactorDslRegistry registry,
                            FactorDslValidationService validation) {
        this.registry = registry;
        this.validation = validation;
    }

    @Override public String id() { return "factor-lab"; }
    @Override public String title() { return "因子实验室"; }

    /** factor_create 只存不可执行的 draft（静态解析，不读行情）；factor_validate 只读。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "factor_create".equals(toolName);
    }

    /** 样本校验是只读求值；HEAVY 用于并发限流，不再逐次审批。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "factor_validate".equals(toolName);
    }

    @Override
    public String whenToUse() {
        return "用户想设计、检查、保存或管理自定义因子表达式时：先写 DSL 源码，"
            + "factor_create 保存 draft，factor_validate 在历史样本上验证覆盖率与分布。"
            + "验证通过（VALIDATED/PUBLISHED）后可经 factor_run 生成 PIT 面板参与自定义画像筛选/单策略及多策略回测；"
            + "draft 不参与评分/筛选/回测。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String owner = run.get("userId", String.class);
        return List.of(
            ToolDef.builder("factor_create")
                .description("保存因子 DSL 草稿（只解析+静态校验，不读取行情）。"
                    + "source 为 factor <id> { ... } 源码；保存后为 draft，不进入评分/回测。")
                .param("id", "因子 slug（[a-z][a-z0-9_]{1,63}，须与源码 factor 名一致）")
                .param("name", "显示名（1-80 字符）")
                .param("description", "描述（可选，≤500 字符）", false)
                .param("source", "DSL 源码（≤64 KiB）")
                .param("tags", "array", false, "标签数组（≤10 个）")
                .timeoutMs(10_000)
                .executor(args -> {
                    String name = str(args, "name");
                    String desc = str(args, "description");
                    var tags = strings(args.getArray("tags"));
                    if (name == null || name.isBlank() || name.length() > 80) {
                        return reply(fail("INVALID_ARGUMENT", "name 长度需在 1-80"));
                    }
                    if (desc != null && desc.length() > 500) {
                        return reply(fail("INVALID_ARGUMENT", "description 不能超过 500 字符"));
                    }
                    if (tags.size() > 10 || tags.stream().anyMatch(t -> t == null
                            || t.length() < 1 || t.length() > 32)) {
                        return reply(fail("INVALID_ARGUMENT", "tags 最多 10 个且每个 1-32 字符"));
                    }
                    Map<String, Object> body;
                    try {
                        body = registryResult(registry.createDraft(
                            str(args, "id"), name, desc,
                            str(args, "source"), tags, owner));
                    } catch (RuntimeException e) {
                        body = fail("OTHER", message(e));
                    }
                    return reply(body);
                })
                .build(),
            ToolDef.builder("factor_validate")
                .description("在历史样本上校验因子（source 或 factorId 二选一）：解析/类型检查+"
                    + "样本求值，返回覆盖率/分布/预览；可选 horizons 计算 forward-return 研究证据。只读，不保存不发布。")
                .param("source", "DSL 源码（与 factorId 二选一）", false)
                .param("factorId", "已保存 id 或 custom:id@version（与 source 二选一）", false)
                .param("params", "object", false, "覆盖 DSL 参数默认值")
                .param("start", "YYYY-MM-DD（包含）")
                .param("end", "YYYY-MM-DD（包含）")
                .param("codes", "array", false, "最多 50 个代码；缺省按流动性抽样")
                .param("universe", "默认 CN（v1 仅支持）", false)
                .param("maxRows", "integer", false, "预览/行数上限（默认 20000，上限 50000）")
                .param("horizons", "array", false, "可选研究验证 forward-return horizons（1..120 交易日，如 [5,20]）")
                .readOnly()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> {
                    Map<String, Object> params = new LinkedHashMap<>();
                    if (args.getObject("params") != null) {
                        for (String k : args.getObject("params").keySet()) {
                            params.put(k, args.getObject("params").get(k));
                        }
                    }
                    var codes = strings(args.getArray("codes"));
                    if (codes.size() > FactorDslValidationService.MAX_CODES) {
                        return reply(fail("INVALID_ARGUMENT", "codes 最多 "
                            + FactorDslValidationService.MAX_CODES + " 个"));
                    }
                    Map<String, Object> report;
                    List<Integer> horizons = new ArrayList<>();
                    if (args.getArray("horizons") != null) {
                        for (Object h : args.getArray("horizons").toList()) {
                            if (!(h instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())
                                    || n.doubleValue() < 1 || n.doubleValue() > 120) {
                                return reply(fail("INVALID_ARGUMENT", "horizons 需为 1..120 的整数数组"));
                            }
                            horizons.add(n.intValue());
                        }
                    }
                    try {
                        report = validation.validate(str(args, "source"), str(args, "factorId"),
                            params, str(args, "start"), str(args, "end"),
                            codes, str(args, "universe"), args.getInt("maxRows"), horizons);
                    } catch (RuntimeException e) {
                        report = fail("OTHER", message(e));
                    }
                    return reply(report);
                })
                .build(),
            ToolDef.builder("factor_get")
                .description("读取已保存因子的元数据与源码（不含求值）。")
                .param("factorId", "id 或 custom:id@version")
                .param("version", "integer", false, "指定版本；缺省最新")
                .readOnly()
                .maxOutputChars(80_000)
                .timeoutMs(5_000)
                .executor(args -> {
                    Integer ver = args.getInt("version");
                    String fid = str(args, "factorId");
                    DslArtifact a;
                    if (fid != null && fid.contains("@")) {
                        a = registry.resolve(fid);
                        if (a != null && ver != null && a.version() != ver) a = null;
                    } else {
                        a = ver != null ? registry.get(fid, ver) : registry.resolve(fid);
                    }
                    if (a == null) return reply(fail("INVALID_ARGUMENT", "因子不存在"));
                    var m = new LinkedHashMap<String, Object>();
                    m.put("ok", true);
                    m.put("factor", a.toMap());
                    return ToolReply.ok(JsonUtils.toJson(m));
                })
                .build(),
            ToolDef.builder("factor_list")
                .description("列出已保存因子摘要（默认 20，上限 100）。")
                .param("status", "draft/validated/published/...", false)
                .param("tag", "标签过滤", false)
                .param("limit", "integer", false, "默认 20，上限 100")
                .readOnly()
                .maxOutputChars(80_000)
                .timeoutMs(5_000)
                .executor(args -> {
                    String status = str(args, "status");
                    if (status != null && !status.isBlank()
                        && com.jujin.harness.factor.dsl.DslStatus.parse(status) == null) {
                        return reply(fail("INVALID_ARGUMENT", "未知 status: " + status));
                    }
                    var items = registry.list(status, str(args, "tag"), args.getInt("limit"))
                        .stream().map(FactorLabAbility::summary).toList();
                    var m = new LinkedHashMap<String, Object>();
                    m.put("ok", true);
                    m.put("count", items.size());
                    m.put("items", items);
                    return ToolReply.ok(JsonUtils.toJson(m));
                })
                .build()
        );
    }

    /** list 摘要：绝不包含 source。 */
    private static Map<String, Object> summary(DslArtifact a) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", a.id());
        m.put("version", a.version());
        m.put("ref", "custom:" + a.id() + "@" + a.version());
        m.put("status", a.status().wire());
        m.put("name", a.name());
        m.put("tags", a.tags());
        m.put("sourceHash", a.sourceHash());
        m.put("updatedAt", a.updatedAt());
        return m;
    }

    private static Map<String, Object> registryResult(FactorDslRegistry.Result r) {
        if (r.ok()) {
            var f = new LinkedHashMap<String, Object>();
            f.put("id", r.artifact().id());
            f.put("ref", "custom:" + r.artifact().id() + "@" + r.artifact().version());
            f.put("version", r.artifact().version());
            f.put("status", r.artifact().status().wire());
            f.put("sourceHash", r.artifact().sourceHash());
            f.put("warnings", List.of());
            var m = new LinkedHashMap<String, Object>();
            m.put("ok", true);
            m.put("factor", f);
            return m;
        }
        return failWithPos(r.code(), r.message(), r.line(), r.column());
    }

    private static Map<String, Object> failWithPos(String code, String message, int line,
                                                   int column) {
        var body = fail(code, message);
        if (line > 0) {
            var err = new LinkedHashMap<String, Object>();
            err.put("code", code == null ? "OTHER" : code);
            err.put("message", message == null ? "" : message);
            err.put("line", line);
            err.put("column", column);
            body.put("error", err);
        }
        return body;
    }

    private static Map<String, Object> fail(String code, String message) {
        var m = new LinkedHashMap<String, Object>();
        m.put("ok", false);
        m.put("error", Map.of("code", code == null ? "OTHER" : code,
            "message", message == null ? "" : message));
        return m;
    }

    private static ToolReply reply(Map<String, Object> body) {
        String json = JsonUtils.toJson(body);
        if (Boolean.TRUE.equals(body.get("ok"))) return ToolReply.ok(json);
        String code = "OTHER";
        if (body.get("error") instanceof Map<?, ?> e && e.get("code") != null) {
            code = String.valueOf(e.get("code"));
        }
        return ToolReply.error(json, kind(code));
    }

    private static ToolErrorKind kind(String code) {
        return switch (code) {
            case "PARSE_ERROR", "TYPE_ERROR", "UNKNOWN_FIELD", "UNKNOWN_FUNCTION",
                 "UNSUPPORTED_FIELD", "UNKNOWN_PARAM", "PARAM_OUT_OF_RANGE",
                 "LIMIT_EXCEEDED", "INVALID_DATE_RANGE", "INVALID_ARGUMENT",
                 "CONFLICT" ->
                ToolErrorKind.INVALID_ARGUMENT;
            case "NO_DATA" -> ToolErrorKind.NO_DATA;
            case "TIMEOUT" -> ToolErrorKind.TIMEOUT;
            case "RESOURCE_BUSY" -> ToolErrorKind.RESOURCE_BUSY;
            default -> ToolErrorKind.OTHER;
        };
    }

    private static String str(JsonObject args, String key) {
        return args != null ? args.getString(key) : null;
    }

    private static List<String> strings(com.jujin.freeway.commons.json.JsonArray arr) {
        if (arr == null) return List.of();
        return arr.toList().stream().map(String::valueOf).toList();
    }

    private static String message(Throwable t) {
        return t.getMessage() == null || t.getMessage().isBlank()
            ? t.getClass().getSimpleName() : t.getMessage();
    }
}
