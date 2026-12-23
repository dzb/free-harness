package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AnalysisAbility;
import com.jujin.harness.agent.ability.AnalysisAbilityRegistry;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;


/** 编排能力单测 — 追问预算、SSE 合成事件、未知维度兜底、聚焦回答契约。 */
class ResearchOrchestrationAbilityTest {

    /** 桩分析能力 — 记录收到的追问。 */
    private static AnalysisAbilityRegistry registryWith(String id, String title,
                                                        List<String> received) {
        AnalysisAbility a = new AnalysisAbility() {
            @Override public String id() { return id; }
            @Override public String title() { return title; }
            @Override public String whenToUse() { return "W"; }
            @Override public String analyze(String question, String priorReport,
                                            Ability.Bindings run) {
                received.add(question + "|" + (priorReport != null ? priorReport : ""));
                return "【聚焦回答】" + question;
            }
        };
        return new AnalysisAbilityRegistry(List.of(a));
    }

    private static ToolDef askTool(AnalysisAbilityRegistry registry,
                                   DiagnosisEvent.Listener listener) {
        var ability = new ResearchOrchestrationAbility(registry);
        var run = new java.util.LinkedHashMap<String, Object>();
        run.put("listener", listener);   // 可空 — Map.of 不收 null
        run.put("reports", Map.of("analyst-fundamentals", "原报告：ROE 连续两季下滑"));
        run.put("styleCtx", "");
        run.put("marketLabel", "A股");
        return ability.tools(Ability.Bindings.of(run)).get(0);
    }

    @Test
    void budgetCappedAtThree() throws Exception {
        var received = new ArrayList<String>();
        var tool = askTool(registryWith("analyst-fundamentals", "基本面分析", received),
            null);

        for (int i = 0; i < 4; i++) {
            String out = tool.execute(JsonUtils.parseObject(
                "{\"role\":\"fundamentals\",\"question\":\"问题" + i + "\"}"));
            if (i < ResearchOrchestrationAbility.MAX_ASKS)
                assertTrue(out.contains("聚焦回答"), "第 " + (i + 1) + " 次应执行: " + out);
            else
                assertTrue(out.contains("预算已用完"), "第 " + (i + 1) + " 次应被预算拦下: " + out);
        }
        assertEquals(3, received.size(), "实际执行恰 3 次");
    }

    @Test
    void sseSyntheticEventsEmitted() throws Exception {
        var events = new java.util.concurrent.ConcurrentLinkedQueue<DiagnosisEvent>();
        DiagnosisEvent.Listener listener = events::add;
        var tool = askTool(registryWith("analyst-fundamentals", "基本面分析",
            new ArrayList<>()), listener);

        tool.execute(JsonUtils.parseObject(
            "{\"role\":\"fundamentals\",\"question\":\"产线投产改变折旧假设吗\"}"));

        assertEquals(2, events.size(), "start + done");
        var it = events.iterator();
        var start = it.next();
        var done = it.next();
        assertEquals("start", start.status());
        assertEquals("ask_fundamentals", start.node());
        assertTrue(start.label().contains("追问"), start.label());
        assertEquals("done", done.status());
        assertFalse(done.extra().get("summary").isEmpty());
    }

    @Test
    void unknownRoleReadableError() throws Exception {
        var tool = askTool(registryWith("analyst-market", "技术面分析", new ArrayList<>()), null);
        var args = JsonUtils.parseObject(
            "{\"role\":\"ghost\",\"question\":\"?\"}");
        String out = tool.execute(args);
        assertTrue(out.startsWith("未知分析师维度"), out);
        var reply = tool.executeReply(args);
        assertFalse(reply.ok());
        assertEquals(com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT,
            reply.errorKind(), "business error must use structured ToolReply");
    }

    @Test
    void blankQuestionRejectedWithoutSpendingBudget() throws Exception {
        var received = new ArrayList<String>();
        var tool = askTool(registryWith("analyst-market", "技术面分析", received), null);
        String out = tool.execute(JsonUtils.parseObject("{\"role\":\"market\",\"question\":\" \"}"));
        assertTrue(out.contains("缺失"));
        assertEquals(0, received.size());
        // 预算未被空问题消耗
        String out2 = tool.execute(JsonUtils.parseObject("{\"role\":\"market\",\"question\":\"真问题\"}"));
        assertTrue(out2.contains("聚焦回答"));
    }

    @Test
    void priorReportFlowsThrough() throws Exception {
        var received = new ArrayList<String>();
        var tool = askTool(registryWith("analyst-fundamentals", "基本面分析", received), null);
        tool.execute(JsonUtils.parseObject("{\"role\":\"fundamentals\",\"question\":\"折旧假设?\"}"));
        assertEquals(1, received.size());
        assertTrue(received.get(0).contains("ROE 连续两季下滑"), "原报告应随追问带给分析师");
    }

    @Test
    void readOnlyToolAutoAllows() throws Exception {
        var ability = new ResearchOrchestrationAbility(registryWith("a", "A", new ArrayList<>()));
        assertTrue(ability.autoAllow("ask_analyst", true), "只读 → 缺省放行");
    }
}
