package com.jujin.harness.diagnosis.prompt;

import com.jujin.harness.diagnosis.AnalystRegistry;
import com.jujin.harness.diagnosis.dag.DiagnosisInterceptor;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 角色目录单源契约：14 角色齐全、id 与 SSE/FlowContext 事实 id 全等
 * （与 DiagnosisInterceptor.NODE_LABELS 双向钉住）、分析师与 AnalystRegistry
 * 对齐、决策权唯一性、prompt 身份常量与渲染文本一致。
 */
class RoleCatalogTest {

    @Test
    void fourteenRolesWithUniqueIds() {
        assertEquals(14, RoleCatalog.ALL.size(), "角色数：7 分析师 + 7 核心节点");
        var ids = RoleCatalog.ALL.stream().map(RoleCatalog.Role::id).toList();
        assertEquals(ids.size(), ids.stream().distinct().count(), "roleId 不得重复");
    }

    @Test
    void roleIdsAreCoveredByNodeLabels() {
        // RoleCatalog.id ⊆ NODE_LABELS key——每个角色必须有节点动作名（SSE 展示）。
        // 反向不要求全等：collect/quality_gate/neutral_debate/completeness 是流程
        // 动作节点，无角色身份（轮次 2 语义：角色目录 ≠ 节点动作目录）。
        var labelKeys = DiagnosisInterceptor.nodeLabels().keySet();
        for (var r : RoleCatalog.ALL) {
            assertTrue(labelKeys.contains(r.id()),
                "角色 " + r.id() + " 在 NODE_LABELS 无动作名（SSE 将无法展示）");
        }
    }

    @Test
    void analystsAlignWithRegistry() {
        // 7 分析师的 role/显示名与 AnalystRegistry 一致（分析师显示名 = registry.label + "分析师"）
        for (var e : AnalystRegistry.ALL) {
            var r = RoleCatalog.byId(e.role());
            assertNotNull(r, "registry 角色 " + e.role() + " 未进目录");
            assertEquals(e.label() + "分析师", r.displayName(), e.role() + " 显示名漂移");
            assertEquals(RoleCatalog.Right.ANALYST, r.right());
        }
    }

    @Test
    void decisionRightIsUniqueToPm() {
        var decision = RoleCatalog.ALL.stream()
            .filter(r -> r.right() == RoleCatalog.Right.DECISION).toList();
        assertEquals(1, decision.size(), "决策权必须唯一");
        assertEquals("pm", decision.get(0).id());
        // manager 是质询/综合，无决策权（轮次 7 治理：角色边界声明）
        var manager = RoleCatalog.byId("manager");
        assertEquals(RoleCatalog.Right.INQUIRY_SYNTHESIS, manager.right());
    }

    @Test
    void identityConstantsMatchCatalog() {
        // prompt 常量 ⇔ 目录表（ResearchManager/DiagnosisPrompts 拼接源）
        assertEquals(RoleCatalog.IDENTITY_MANAGER, RoleCatalog.byId("manager").identity());
        assertEquals(RoleCatalog.IDENTITY_PM, RoleCatalog.byId("pm").identity());
        // PmPromptTest 钉渲染含 "Portfolio Manager"——常量漂移会先在这里炸
        assertTrue(DiagnosisPrompts.pm(com.jujin.harness.market.Market.CN, "value")
            .contains(RoleCatalog.IDENTITY_PM), "PM prompt 渲染必须含目录身份");
        assertTrue(DiagnosisPrompts.pm(com.jujin.harness.market.Market.CN, "value")
            .contains("EVIDENCE IS COMPLETE"), "PM 纯推理声明（轮次 7）不得回归");
    }

    @Test
    void everyRoleHasNonTrivialDutyAndDisplayName() {
        for (var r : RoleCatalog.ALL) {
            assertNotNull(r.duty(), r.id() + " 缺职责");
            assertTrue(r.duty().length() >= 6, r.id() + " 职责描述过于简略");
            assertNotNull(r.displayName(), r.id() + " 缺中文显示名");
            assertNotNull(r.identity(), r.id() + " 缺 prompt 英文身份");
        }
    }
}
