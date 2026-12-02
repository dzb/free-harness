package com.jujin.harness.market.handler;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.ability.MoneyFlowAbility;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 两融/北向只读数据面（TUI 仪表盘用）。
 *
 * <p>直接复用 {@link MoneyFlowAbility} 的工具执行路径，保证 TUI 看到的数值、
 * 单位与“北向净流入不可得”的口径和 agent 工具完全一致，不另写一套格式化。
 */
public final class MoneyFlowHandlers {

    private MoneyFlowHandlers() {}

    /** GET /api/margin?periods=20[&code=600519] */
    public static final class Margin implements RouteHandler {
        private final MoneyFlowAbility ability;

        public Margin(@Inject MoneyFlowAbility ability) { this.ability = ability; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            int periods = intParam(ctx, "periods", 20);
            String code = DataUtils.queryParam(ctx, "code");
            var args = new LinkedHashMap<String, Object>();
            args.put("periods", periods);
            if (code != null && !code.isBlank()) args.put("code", code);
            ctx.sendJson(200, execute(ability, "get_margin_data", args));
        }
    }

    /** GET /api/northbound?top=10 */
    public static final class Northbound implements RouteHandler {
        private final MoneyFlowAbility ability;

        public Northbound(@Inject MoneyFlowAbility ability) { this.ability = ability; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            int top = intParam(ctx, "top", 10);
            var args = new LinkedHashMap<String, Object>();
            args.put("top", top);
            ctx.sendJson(200, execute(ability, "get_northbound", args));
        }
    }

    private static Map<String, Object> execute(MoneyFlowAbility ability, String toolName,
                                               Map<String, Object> args) throws Exception {
        if (ability == null) return Map.of("error", "moneyflow ability 未接入");
        var tool = ability.tools(Ability.Bindings.NONE).stream()
            .filter(t -> toolName.equals(t.name())).findFirst().orElse(null);
        if (tool == null) return Map.of("error", "tool 不存在: " + toolName);
        String raw = tool.execute(JsonUtils.parseObject(JsonUtils.toJson(args)));
        JsonObject obj = raw != null && raw.strip().startsWith("{")
            ? JsonUtils.parseObject(raw) : null;
        return obj != null ? obj.toMap() : Map.of("error", raw != null ? raw : "空结果");
    }

    private static int intParam(HttpExchange ctx, String name, int def) {
        String raw = DataUtils.queryParam(ctx, name);
        try {
            return raw == null || raw.isBlank() ? def : Integer.parseInt(raw.strip());
        } catch (Exception e) {
            return def;
        }
    }
}
