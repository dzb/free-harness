package com.jujin.harness.diagnosis.role;
import com.jujin.harness.diagnosis.prompt.DiagnosisPrompts;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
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
        for (var e : AnalystRegistry.ALL) {
            var r = RoleCatalog.byId(e.role());
            assertNotNull(r, "registry 角色 " + e.role() + " 未进目录");
            assertEquals(e.label() + "分析师", r.displayName(), e.role() + " 显示名漂移");
            assertEquals(RoleCatalog.Right.ANALYST, r.right());
            assertEquals(RoleCatalog.Category.ANALYST, r.category());
        }
        // 分析师 id 全部带 analyst_ 类别前缀（多成员类别规则）
        for (var r : RoleCatalog.analysts()) {
            assertTrue(r.id().startsWith("analyst_"), r.id() + " 缺类别前缀");
        }
    }

    @Test
    void aliasesCoverThreeGenerations() {
        // 别名表覆盖三代旧形态——记忆/账本读侧靠它归一
        assertEquals(RoleCatalog.ID_TECHNICAL, RoleCatalog.normalizeLegacy("role_market"));
        assertEquals(RoleCatalog.ID_TECHNICAL, RoleCatalog.normalizeLegacy("market"));
        assertEquals(RoleCatalog.ID_TECHNICAL, RoleCatalog.normalizeLegacy("analyst-market"));
        assertEquals(RoleCatalog.ID_FUNDAMENTALS, RoleCatalog.normalizeLegacy("role_fundamentals"));
        assertEquals("debate_bull_0", RoleCatalog.normalizeLegacy("bull_0"));
        // 新 id 与无关值原样透传（不误伤）
        assertEquals(RoleCatalog.ID_TECHNICAL, RoleCatalog.normalizeLegacy(RoleCatalog.ID_TECHNICAL));
        assertEquals("unknown_thing", RoleCatalog.normalizeLegacy("unknown_thing"));
        assertNull(RoleCatalog.normalizeLegacy(null));
        // 别名值必须全部是已注册 id 或合法新形态（防别名表写错指向幽灵 id）
        for (var e : RoleCatalog.aliases().entrySet()) {
            String v = e.getValue();
            boolean ok = RoleCatalog.byId(v) != null || v.startsWith("debate_");
            assertTrue(ok, "别名 " + e.getKey() + " -> " + v + " 指向未注册 id");
        }
    }

    @Test
    void singleMemberCategoriesHaveNoPrefix() {
        // 命名规则：前缀只给多成员类别——单成员角色 id 不得含类别前缀
        for (var r : RoleCatalog.ALL) {
            if (r.category() == RoleCatalog.Category.ANALYST) continue;
            assertFalse(r.id().startsWith("analyst_"),
                r.id() + " 非分析师却用 analyst_ 前缀");
        }
    }

    @Test
    void decisionRightIsUniqueToPm() {
        var decision = RoleCatalog.ALL.stream()
            .filter(r -> r.right() == RoleCatalog.Right.DECISION).toList();
        assertEquals(1, decision.size(), "决策权必须唯一");
        assertEquals(RoleCatalog.ID_PM, decision.get(0).id());
        // manager 是质询/综合，无决策权（轮次 7 治理：角色边界声明）
        var manager = RoleCatalog.byId(RoleCatalog.ID_MANAGER);
        assertEquals(RoleCatalog.Right.INQUIRY_SYNTHESIS, manager.right());
    }

    @Test
    void identityConstantsMatchCatalog() {
        // prompt 常量 ⇔ 目录表（ResearchManager/DiagnosisPrompts 拼接源）
        assertEquals(RoleCatalog.IDENTITY_MANAGER, RoleCatalog.byId(RoleCatalog.ID_MANAGER).identity());
        assertEquals(RoleCatalog.IDENTITY_PM, RoleCatalog.byId(RoleCatalog.ID_PM).identity());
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
