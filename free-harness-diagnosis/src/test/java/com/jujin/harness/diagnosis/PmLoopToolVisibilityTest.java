package com.jujin.harness.diagnosis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.runner.TurnChat;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.diagnosis.ability.ResearchOrchestrationAbility;
import com.jujin.harness.infra.memory.MemoryAbility;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.ability.DataRouterAbility;
import com.jujin.harness.market.ability.MarketDataAbility;
import com.jujin.harness.market.ability.QuotesAbility;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对话诊股 quick（PM loop）不可挂起：工具面上不能出现 preflight=ASK 的工具，
 * 否则模型会调用它们、只拿到「待人工审批」文本，却永远没有 HITL 卡可批。
 * 2026-12-24 实测：batch_valuations / ensure_data 被模型调用后显示为失败。
 */
class PmLoopToolVisibilityTest {

    @Test
    void quickDiagnosisFaceHidesToolsThatCanOnlyAskWithoutHitl() throws Exception {
        var abilities = new AbilityRegistry(List.of(
            new ResearchOrchestrationAbility(null),
            new QuotesAbility(null, null, null, null, null),
            new MarketDataAbility(null, null, null),
            new DataRouterAbility(null, null),
            new MemoryAbility(null)));
        var captured = new ArrayList<String>();
        TurnChat chat = new TurnChat() {
            @Override public TurnReply turn(List<Map<String, Object>> messages, List<ToolDef> tools) {
                tools.forEach(t -> captured.add(t.name()));
                return new TurnReply("{}", List.of(), null);
            }
            @Override public JsonObject structured(String systemPrompt, String userMessage) {
                return JsonUtils.parseObject("{}");
            }
        };
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var runner = new AgentRunner(chat, runtime, abilities,
            new ReviewGate((v, e, s) -> ReviewPolicy.Review.fp()), AgentRunner.RunBudget.of(3));

        runner.run(PmLoopDiagnosis.SPEC,
            Ability.Bindings.of(Map.of("code", "600519", "market", Market.CN)),
            "请分析 600519", new AgentRunner.Options("preamble", null, false));

        assertTrue(captured.contains("get_quote"), captured.toString());
        assertTrue(captured.contains("ask_analyst"), captured.toString());
        assertTrue(captured.contains("data_status"), captured.toString());
        // 只读/幂等分析已有 owner 的 autoAllowHeavy 放行，quick 诊断应重新可见并可直接取证。
        assertTrue(captured.contains("batch_valuations"), captured.toString());
        assertTrue(captured.contains("ensure_data"), captured.toString());
        for (String blocked : List.of("backfill_data", "memory_write")) {
            assertFalse(captured.contains(blocked),
                "quick 诊断不可挂起，不应向模型暴露仍需审批的 " + blocked + "：" + captured);
        }
    }
}
