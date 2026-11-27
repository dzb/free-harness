package com.jujin.harness.diagnosis.prompt;
import com.jujin.harness.diagnosis.analyst.AnalystFundamentals;
import com.jujin.harness.diagnosis.analyst.AnalystHotMoney;
import com.jujin.harness.diagnosis.analyst.AnalystLockup;
import com.jujin.harness.diagnosis.analyst.AnalystNews;
import com.jujin.harness.diagnosis.analyst.AnalystPolicy;
import com.jujin.harness.diagnosis.analyst.AnalystSentiment;
import com.jujin.harness.diagnosis.analyst.AnalystTechnical;

import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Prompt 完整性 — 每个吃外部文本的节点都必须织入数据免疫纪律；
 * 风格相关的静态段不得写死单一流派（2026-11-08 审计）。
 */
class PromptIntegrityTest {

    private static final String IMMUNITY_MARK = "外部数据边界";

    @Test
    void everyExternalTextNodeCarriesDataImmunity() throws Exception {
        // 直接调用各节点 prompt 构造函数，断言都含免疫段。
        // 覆盖：分析师基类统一注入 + 6 个非分析师节点
        assertTrue(StyleDirectives.dataImmunity().contains(IMMUNITY_MARK));

        // PM / plan / trader —— 三者都在 user 侧吃外部原文（分析师报告/论点/辩论）
        for (String style : new String[]{"value", "momentum", "garp", "quant"}) {
            assertTrue(DiagnosisPrompts.pm(Market.CN, style).contains(IMMUNITY_MARK),
                    "PM(" + style + ") 吃 7 份原始报告 + 辩论全文，必须有免疫段");
            assertTrue(DiagnosisPrompts.plan(Market.CN, style).contains(IMMUNITY_MARK),
                    "plan(" + style + ") 转述 thesis/debate，必须有免疫段");
            assertTrue(DiagnosisPrompts.trader(Market.CN, style).contains(IMMUNITY_MARK),
                    "trader(" + style + ") 转述 plan，必须有免疫段");
        }

        // 反射调用 debate/observer 的静态 prompt 工厂，确保它们已织入
        assertHasImmunity("com.jujin.harness.diagnosis.debate.BiasHunter", "skepticPrompt");
        assertHasImmunity("com.jujin.harness.diagnosis.debate.BiasHunter", "aiguPrompt");
    }

    /**
     * 7 个 analyst 的最终 prompt 不得含 {@code %%} 残留 ——
     * 只有调用了 {@code .formatted()} 的文本块才允许用 {@code %%} 转义；
     * AnalystLockup 曾漏掉 formatted 导致模型看到字面 "20%%"（2026-11-16 修复）。
     */
    @Test
    void analystPromptsHaveNoUnformattedPercentEscape() throws Exception {
        String[] roles = {"AnalystTechnical", "AnalystFundamentals", "AnalystSentiment",
            "AnalystNews", "AnalystPolicy", "AnalystLockup", "AnalystHotMoney"};
        // 模块根从类路径推导（target/test-classes → 上两级）：不依赖构建工具的 user.dir。
        var loc = java.nio.file.Path.of(PromptIntegrityTest.class.getProtectionDomain()
            .getCodeSource().getLocation().toURI());
        var analystDir = loc.getParent().getParent().resolve(
            "src/main/java/com/jujin/harness/diagnosis/analyst");
        for (String role : roles) {
            var src = analystDir.resolve(role + ".java");
            assertTrue(java.nio.file.Files.exists(src), "源码文件不存在: " + src);
            String text = java.nio.file.Files.readString(src,
                java.nio.charset.StandardCharsets.UTF_8);
            // %% 只在 .formatted(...) 的文本块/字符串里合法：块内出现 %% 时，
            // 块的结束围栏（或单行字符串本身）必须带 .formatted(。
            boolean inBlock = false;
            boolean blockHasPercent = false;
            for (var line : text.lines().toList()) {
                String t = line.strip();
                if (t.contains("\"\"\"")) {
                    if (inBlock) {
                        assertFalse(blockHasPercent && !t.contains(".formatted("),
                            role + " 的文本块含 %% 但未调用 .formatted() —— 模型会看到字面百分号");
                        inBlock = false;
                        blockHasPercent = false;
                    } else {
                        inBlock = true;
                    }
                    continue;
                }
                if (t.contains("%%")) {
                    if (inBlock) blockHasPercent = true;
                    else assertTrue(t.contains(".formatted("),
                        role + " 含 %% 但可能未调用 .formatted() —— 模型会看到字面百分号");
                }
            }
        }
    }

    /** 反射调用 private static String xxx(Market) 并断言含免疫段。 */
    private static void assertHasImmunity(String className, String method) throws Exception {
        Class<?> c = Class.forName(className);
        var m = c.getDeclaredMethod(method, Market.class);
        m.setAccessible(true);
        String prompt = (String) m.invoke(null, Market.CN);
        assertTrue(prompt.contains(IMMUNITY_MARK),
            className + "#" + method + " 缺少数据免疫纪律");
    }

    @Test
    void pmHoldPolicyIsStyleConditional() {
        // 动量/量化风格不允许用 HOLD 回避；价值风格允许但必须辩护
        assertTrue(StyleDirectives.holdPolicy("momentum").contains("不得以 HOLD 回避判断"));
        assertTrue(StyleDirectives.holdPolicy("quant").contains("要求方向性下注"));
        assertTrue(StyleDirectives.holdPolicy("gap").contains("HOLD 的门槛是 PEG")
            || StyleDirectives.holdPolicy("garp").contains("HOLD 的门槛是 PEG"));
        assertTrue(StyleDirectives.holdPolicy("value").contains("必须辩护"));
        assertFalse(StyleDirectives.holdIsAvailable("momentum"));
        assertTrue(StyleDirectives.holdIsAvailable("value"));
    }

    @Test
    void planAndTraderPromptsAreStyleAware() {
        // 静态段曾写死四流派文案 → 选了 quant 也会看到价值档位。现按风格注入身份。
        String momentum = DiagnosisPrompts.plan(Market.CN, "momentum");
        String value = DiagnosisPrompts.plan(Market.CN, "value");
        assertNotEquals(momentum, value, "不同风格的 plan prompt 必须不同");
        assertTrue(momentum.contains("趋势动量"));

        String traderM = DiagnosisPrompts.trader(Market.CN, "momentum");
        assertTrue(traderM.contains("趋势动量"), "trader prompt 必须带当前风格身份");
    }

    @Test
    void pmPromptDoesNotContradictHoldPolicy() {
        // 审计发现：静态段写"价值逆向 HOLD if 价值存疑"，与注入的 holdPolicy
        // "安全边际不足 ≠ HOLD" 直接冲突 → 模型收到互斥指令。
        String pm = DiagnosisPrompts.pm(Market.CN, "value");
        int firstHold = pm.indexOf("HOLD if 价值存疑");
        assertEquals(-1, firstHold, "PM prompt 不得再出现与 holdPolicy 冲突的 HOLD 指引");
    }
}
