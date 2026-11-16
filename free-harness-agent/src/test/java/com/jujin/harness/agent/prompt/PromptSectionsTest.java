package com.jujin.harness.agent.prompt;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 段装配器契约：order 排序、空段跳过、"\n\n" 连接、预算 fail-fast。
 */
class PromptSectionsTest {

    @Test
    void ordersAndSkipsBlankSections() {
        String out = PromptSections.assemble("prefix",
            new PromptSections.Section("late", 30, "C"),
            new PromptSections.Section("early", 10, null),
            new PromptSections.Section("mid", 20, "  "),
            new PromptSections.Section("first", 15, "A"));
        assertEquals("prefix\n\nA\n\nC", out);
    }

    @Test
    void sameOrderStabilizesByName() {
        String out = PromptSections.assemble(null,
            new PromptSections.Section("beta", 10, "B"),
            new PromptSections.Section("alpha", 10, "A"));
        assertEquals("A\n\nB", out);
    }

    @Test
    void nullPrefixDropped() {
        assertEquals("X", PromptSections.assemble(null,
            new PromptSections.Section("s", 0, "X")));
        assertEquals("X", PromptSections.assemble("  ", 
            new PromptSections.Section("s", 0, "X")));
    }

    @Test
    void budgetExceededFailsFast() {
        var big = List.of(new PromptSections.Section("big", 0, "x".repeat(100)));
        var ex = assertThrows(PromptSections.BudgetExceeded.class,
            () -> PromptSections.assemble(null, 50, big.toArray(new PromptSections.Section[0])));
        assertTrue(ex.getMessage().contains("big"), "错误信息点名超限段");
        // 无预算闸时放行
        assertEquals("x".repeat(100), PromptSections.assemble(null, 0,
            big.toArray(new PromptSections.Section[0])));
    }

    @Test
    void runnerShapeContract() {
        // runner 骨架引用的段序（preamble → objective → criteria → rules → output）
        String out = PromptSections.assemble("preamble",
            new PromptSections.Section("objective", 10, "## Objective\nwin"),
            new PromptSections.Section("criteria", 20, "## Success Criteria\ndone"),
            new PromptSections.Section("rules", 30, "## Rules\n- r1\n"),
            new PromptSections.Section("output", 40, "## 输出格式"));
        assertTrue(out.startsWith("preamble\n\n## Objective"));
        // rules 段自带尾行 \n，装配器再补 "\n\n" 分隔 → 三连换行是合法形状
        assertTrue(out.contains("## Rules\n- r1\n\n\n## 输出格式"));
        assertTrue(out.indexOf("Objective") < out.indexOf("Success")
            && out.indexOf("Success") < out.indexOf("Rules")
            && out.indexOf("Rules") < out.indexOf("输出格式"));
    }
}
