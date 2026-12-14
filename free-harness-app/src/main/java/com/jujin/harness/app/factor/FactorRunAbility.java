package com.jujin.harness.app.factor;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolErrorKind;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.run.DefaultFactorRunService;
import com.jujin.harness.factor.run.FactorRunRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子运行工具（E2）：factor_run/status/cancel 接 DefaultFactorRunService；
 * screen_factor 仍明确报未实现，等自定义筛选切片接入。
 */
public final class FactorRunAbility implements Ability {

    private final DefaultFactorRunService service;

    /** 契约发现/schema 测试用。 */
    public FactorRunAbility() { this(null); }

    @com.jujin.freeway.ioc.annotation.Inject
    public FactorRunAbility(DefaultFactorRunService service) {
        this.service = service;
    }

    @Override public String id() { return "factor-run"; }
    @Override public String title() { return "因子运行"; }

    @Override
    public String whenToUse() {
        return "需要异步运行已校验/已发布的自定义因子并查询状态时使用；screen_factor 尚未实现。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(
            ToolDef.builder("factor_run")
                .description("提交已校验/已发布自定义因子的异步全量运行，返回 runId；用 factor_run_status 轮询。")
                .param("factorRef", "custom:<id>@vN")
                .param("start", "YYYY-MM-DD")
                .param("end", "YYYY-MM-DD")
                .param("universe", "默认 CN（v1 仅支持）", false)
                .param("params", "object", false, "参数覆盖")
                .param("codes", "array", false, "限定代码（≤500；全市场分批留 E3）")
                .alwaysAsk()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> {
                    if (service == null) return reply(fail("NOT_CONFIGURED", "因子运行服务未配置"));
                    try {
                        var params = args.getObject("params") != null
                            ? args.getObject("params").toMap() : Map.<String, Object>of();
                        var codes = args.getArray("codes") == null ? List.<String>of()
                            : args.getArray("codes").toList().stream()
                                .map(String::valueOf).toList();
                        String runId = service.submit(new FactorRunRequest(
                            args.getString("factorRef"), args.getString("start"),
                            args.getString("end"), args.getString("universe"),
                            params, codes));
                        var m = new LinkedHashMap<String, Object>();
                        m.put("ok", true);
                        m.put("runId", runId);
                        m.put("state", "queued");
                        return ToolReply.ok(JsonUtils.toJson(m));
                    } catch (RuntimeException e) {
                        return reply(fail("INVALID_ARGUMENT", message(e)));
                    }
                })
                .build(),
            ToolDef.builder("factor_run_status")
                .description("查询因子运行状态、进度、行数、覆盖率或错误。")
                .param("runId", "运行 id")
                .readOnly()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (service == null) return reply(fail("NOT_CONFIGURED", "因子运行服务未配置"));
                    var st = service.status(args.getString("runId"));
                    if (st == null) return reply(fail("INVALID_ARGUMENT", "运行不存在"));
                    var m = new LinkedHashMap<String, Object>();
                    m.put("ok", true);
                    var s2 = new LinkedHashMap<String, Object>();
                    s2.put("runId", st.runId());
                    s2.put("factorRef", st.factorRef());
                    s2.put("state", st.state().wire());
                    s2.put("progress", st.progress());
                    s2.put("rows", st.rows());
                    s2.put("dates", st.dates());
                    s2.put("coverage", st.coverage());
                    s2.put("error", st.error());
                    s2.put("startedAt", st.startedAt());
                    s2.put("finishedAt", st.finishedAt());
                    m.put("status", s2);
                    return ToolReply.ok(JsonUtils.toJson(m));
                })
                .build(),
            ToolDef.builder("factor_run_cancel")
                .description("取消排队/运行中的因子运行；幂等。")
                .param("runId", "运行 id")
                .alwaysAsk()
                .timeoutMs(5_000)
                .executor(args -> {
                    if (service == null) return reply(fail("NOT_CONFIGURED", "因子运行服务未配置"));
                    boolean cancelled = service.cancel(args.getString("runId"));
                    var m = new LinkedHashMap<String, Object>();
                    m.put("ok", true);
                    m.put("cancelled", cancelled);
                    return ToolReply.ok(JsonUtils.toJson(m));
                })
                .build(),
            ToolDef.builder("screen_factor")
                .description("按自定义评分画像筛选股票（本切片尚未实现，会明确报错）。")
                .param("profileId", "自定义画像 id")
                .param("date", "YYYY-MM-DD")
                .param("limit", "integer", false, "返回数量")
                .readOnly()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> reply(fail("NOT_IMPLEMENTED",
                    "screen_factor 未实现（E2 仅提供运行骨架）")))
                .build()
        );
    }

    private static ToolReply reply(Map<String, Object> body) {
        String json = JsonUtils.toJson(body);
        if (Boolean.TRUE.equals(body.get("ok"))) return ToolReply.ok(json);
        String code = "OTHER";
        if (body.get("error") instanceof Map<?, ?> e && e.get("code") != null) {
            code = String.valueOf(e.get("code"));
        }
        var kind = switch (code) {
            case "INVALID_ARGUMENT" -> ToolErrorKind.INVALID_ARGUMENT;
            case "NOT_CONFIGURED", "NOT_IMPLEMENTED" -> ToolErrorKind.OTHER;
            default -> ToolErrorKind.OTHER;
        };
        return ToolReply.error(json, kind);
    }

    private static Map<String, Object> fail(String code, String message) {
        var m = new LinkedHashMap<String, Object>();
        m.put("ok", false);
        m.put("error", Map.of("code", code, "message", message == null ? "" : message));
        return m;
    }

    private static String message(Throwable t) {
        return t.getMessage() == null || t.getMessage().isBlank()
            ? t.getClass().getSimpleName() : t.getMessage();
    }
}
