package com.jujin.harness.app.factor;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolErrorKind;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.factor.run.DefaultFactorRunService;
import com.jujin.harness.factor.run.FactorRunRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 因子运行/筛选工具：factor_run/status/cancel 接 DefaultFactorRunService；
 * screen_factor 接 CustomScreenService（E3）。
 */
public final class FactorRunAbility implements Ability {

    private final DefaultFactorRunService service;
    private final CustomScreenService screen;

    /** 契约发现/schema 测试用（执行返回 NOT_CONFIGURED）。 */
    public FactorRunAbility() { this(null, null); }

    public FactorRunAbility(DefaultFactorRunService service) { this(service, null); }

    @com.jujin.freeway.ioc.annotation.Inject
    public FactorRunAbility(DefaultFactorRunService service, CustomScreenService screen) {
        this.service = service;
        this.screen = screen;
    }

    @Override public String id() { return "factor-run"; }
    @Override public String title() { return "因子运行"; }

    /** 取消是幂等、止损型操作；只读查询照常放行。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "factor_run_cancel".equals(toolName);
    }

    /** screen_factor 只读本地面板；HEAVY 用于并发限流，不拦审批。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "screen_factor".equals(toolName);
    }

    @Override
    public String whenToUse() {
        return "需要异步运行已校验/已发布的自定义因子（factor_run 生成 PIT 面板，供自定义画像筛选/"
            + "单策略及多策略回测使用）、查询状态，或按自定义评分画像筛选时使用。";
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
                .param("codes", "array", false, "限定代码（≤6000，全市场）")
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
                .description("按自定义评分画像筛选股票：读取该日 PIT 自定义面板 + 内置因子评分，返回 score 降序候选（params 与 factor_run/回测同义）。")
                .param("profileId", "自定义画像 id")
                .param("date", "YYYY-MM-DD")
                .param("minScore", "number", false, "最低分（0-100）")
                .param("limit", "integer", false, "返回数量（1-100）")
                .param("params", "object", false,
                    "参数覆盖（扁平 {w:10} 或按 custom ref {custom:fa@1:{w:10}}；与 factor_run/回测同义）")
                .readOnly()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> {
                    if (screen == null) return reply(fail("NOT_CONFIGURED", "筛选服务未配置"));
                    String profileId = args.getString("profileId");
                    String date = args.getString("date");
                    if (profileId == null || profileId.isBlank() || date == null
                        || date.isBlank()) {
                        return reply(fail("INVALID_ARGUMENT", "profileId/date 必填"));
                    }
                    try {
                        var asOf = java.time.LocalDate.parse(date);
                        if (asOf.isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
                            return reply(fail("INVALID_ARGUMENT", "date 不得晚于今天"));
                        }
                        Double minScore = args.getDouble("minScore");
                        if (minScore != null && (!Double.isFinite(minScore)
                            || minScore < 0 || minScore > 100)) {
                            return reply(fail("INVALID_ARGUMENT", "minScore 需在 0-100"));
                        }
                        Integer limit = args.getInt("limit");
                        if (limit != null && (limit < 1 || limit > 100)) {
                            return reply(fail("INVALID_ARGUMENT", "limit 需在 1-100"));
                        }
                        Map<String, Object> params = com.jujin.harness.app.factor.FactorParams
                            .parse(args.get("params"));
                        var result = screen.screen(profileId, date, minScore, limit, params);
                        if (result == null) {
                            return reply(fail("INVALID_ARGUMENT", "画像不存在: " + profileId));
                        }
                        var body = new LinkedHashMap<String, Object>(result);
                        body.put("ok", true);
                        return ToolReply.ok(JsonUtils.toJson(body));
                    } catch (java.time.format.DateTimeParseException e) {
                        return reply(fail("INVALID_ARGUMENT", "date 需为 YYYY-MM-DD"));
                    } catch (IllegalArgumentException e) {
                        return reply(fail("INVALID_ARGUMENT", message(e)));
                    } catch (RuntimeException e) {
                        return reply(fail("INVALID_ARGUMENT", message(e)));
                    }
                })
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
