package com.jujin.harness.market.service;
import com.jujin.harness.market.ability.QuotesAbility;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.ability.PortfolioAbility;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** QuotesAbility / PortfolioAbility 工具面形态 + 审批语义单测（只读面，不连外部源）。 */
class BuiltinAbilitiesTest {

    // ── QuotesAbility：面形态与非法入参兜底 ─────────────────

    @Test
    void quotesFaceShape() {
        var a = new QuotesAbility(null, null, null, null, null);
        var tools = a.tools(Ability.Bindings.NONE);
        assertEquals(List.of("batch_quotes", "lookup_stock", "get_quote", "get_valuation", "get_indicator", "get_sector_hot", "get_sector_members"),
            tools.stream().map(ToolDef::name).toList());
        assertTrue(tools.stream().allMatch(ToolDef::readOnly), "行情面必须全只读");
    }

    @Test
    void quotesExecutorsGracefullyWithoutServices() throws Exception {
        // 服务为 null 时不得抛出未知异常炸掉循环——可读错误文本
        var a = new QuotesAbility(null, null, null, null, null);
        var tools = a.tools(Ability.Bindings.NONE);
        for (ToolDef t : tools) {
            String out = t.execute(JsonUtils.parseObject("{\"code\":\"600519\",\"query\":\"茅台\",\"name\":\"ma\"}"));
            assertNotNull(out);
            assertFalse(out.isBlank());
        }
    }

    @Test
    void quotesSchemaIsStrict() {
        var a = new QuotesAbility(null, null, null, null, null);
        for (ToolDef t : a.tools(Ability.Bindings.NONE))
            assertTrue(t.inputSchema().contains("\"additionalProperties\":false"),
                t.name() + " 应带 strict schema");
    }

    // ── PortfolioAbility：审批语义是本批的关键契约 ─────────────

    @Test
    void portfolioApprovalMatrix() {
        var a = new PortfolioAbility(null, null, null);
        assertTrue(a.autoAllow("get_portfolio", true));
        assertTrue(a.autoAllow("list_watchlist", true));
        assertTrue(a.autoAllow("watchlist_add", false), "自选写：低风险显式放行");
        assertTrue(a.autoAllow("watchlist_remove", false), "自选写：低风险显式放行");
        assertTrue(a.autoAllow("alert_add", false), "预警写：低风险显式放行");
        assertTrue(a.autoAllow("alert_remove", false), "预警写：低风险显式放行");
        assertFalse(a.autoAllow("record_trade", false), "成交动作绝不在对话里放行");
        assertFalse(a.autoAllow("unknown_tool", false));
    }

    @Test
    void portfolioFaceHasNoTradeTool() {
        var a = new PortfolioAbility(null, null, null);
        var names = a.tools(Ability.Bindings.NONE).stream().map(ToolDef::name).toList();
        assertEquals(List.of("get_portfolio", "list_watchlist", "watchlist_add",
            "watchlist_set_context", "watchlist_remove", "list_alerts", "alert_add",
            "alert_remove", "portfolio_risk"), names);
        assertFalse(names.contains("record_trade"), "成交不能出现在对话工具面");
    }

    @Test
    void codeNormalizationRejectsGarbage() throws Exception {
        var a = new PortfolioAbility(null, null, null);
        var add = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("watchlist_add")).findFirst().orElseThrow();
        // 无 store（null）——归一失败应先返回错误文本而不是 NPE
        String out = add.execute(JsonUtils.parseObject("{\"codes\":\"abc,600519x\"}"));
        assertTrue(out.contains("非法") || out.contains("缺失"), out);
    }
}
