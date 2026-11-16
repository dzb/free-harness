package com.jujin.harness.agent.prompt;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 声明式 system prompt 段装配器 — 拼序从手艺变契约（cindy
 * {@code assembleSystemPromptSections} 对标）。
 *
 * <p>此前各消费方手写 StringBuilder 拼接：段顺序散落在代码里，谁前谁后靠注释
 * 解释；插一个段要人肉找对位置，顺序调换无报警。装配器把"段 = (名字, 序号,
 * 正文)"声明出来，按 order 排序（同序按 name 稳定）、空段自动跳过、
 * {@code "\n\n"} 连接——拼序变更在 diff 里一行可见。
 *
 * <p>预算语义：{@link #assemble(String, int, Section...)} 对装配结果设硬上限，
 * 超出抛 {@link BudgetExceeded}——会话前静态可判定的溢出不静默截断（截断是
 * 隐性契约变更，cindy-brain 同款 fail-fast）。运行时动态体量的段（检索结果、
 * 记忆块）仍走各消费方的降级裁剪，不在此闸。
 *
 * <p>前缀稳定性纪律（AGENTS.md）不变：order 一经发布即契约——调整既有段序
 * 会打穿 prompt cache 前缀，须按契约变更对待。
 */
public final class PromptSections {

    private PromptSections() {}

    /** 单段。{@code text} 为裸段正文（不含段间分隔空行）；blank/null 段自动跳过。 */
    public record Section(String name, int order, String text) {
        public boolean present() { return text != null && !text.isBlank(); }
    }

    /** 装配结果超出硬预算。 */
    public static final class BudgetExceeded extends RuntimeException {
        public BudgetExceeded(String msg) { super(msg); }
    }

    /** 无预算装配（runner 骨架等自身体量受控的场景）。 */
    public static String assemble(String fixedPrefix, Section... sections) {
        return assemble(fixedPrefix, 0, sections);
    }

    /**
     * 固定顺序装配。
     *
     * @param fixedPrefix 领域 preamble（order 视为最前；null/blank 跳过）
     * @param budgetChars 装配结果硬上限（≤0 = 不设闸）
     */
    public static String assemble(String fixedPrefix, int budgetChars, Section... sections) {
        List<Section> all = new ArrayList<>();
        if (fixedPrefix != null && !fixedPrefix.isBlank())
            all.add(new Section("fixedPrefix", Integer.MIN_VALUE, fixedPrefix));
        all.addAll(Arrays.asList(sections));
        all.sort(java.util.Comparator
            .comparingInt(Section::order)
            .thenComparing(Section::name));
        var sb = new StringBuilder();
        for (var s : all) {
            if (!s.present()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(s.text());
        }
        String out = sb.toString();
        if (budgetChars > 0 && out.length() > budgetChars)
            throw new BudgetExceeded("prompt sections exceed budget: "
                + out.length() + " > " + budgetChars + " chars (sections: "
                + all.stream().filter(Section::present).map(Section::name).toList() + ")");
        return out;
    }
}
