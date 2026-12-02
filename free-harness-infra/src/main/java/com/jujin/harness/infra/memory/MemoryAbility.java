package com.jujin.harness.infra.memory;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;

/**
 * 记忆能力 — agent 的长期记忆读写面（chat agent 工具面成员之一，2026-11-07 审计补选）。
 *
 * <p>工具语义：
 * <ul>
 *   <li>{@code memory_search} — 全文搜索记忆（TTL 过滤，CJK 双路）；无 query 时按类型列出</li>
 *   <li>{@code memory_write} — 写入记忆（类型分类 + key 复用 + importance）</li>
 * </ul>
 *
 * <p>写入会进入 system 尾部并影响后续所有对话，按 P1 安全边界走审批：
 * {@code memory_write} 不再 autoAllow；只读的 {@code memory_search} 自动放行。
 */
public final class MemoryAbility implements Ability {

    private final MemoryStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public MemoryAbility(MemoryStore store) { this.store = store; }

    @Override public String id() { return "memory"; }

    @Override public String title() { return "长期记忆"; }

    @Override public String whenToUse() {
        return "读写长期记忆：搜索过往诊断的认知/纠错/模式，写入新的个股认知或用户偏好。"
            + "\"之前学到了什么\"\"记住这个\"\"上次犯的错\"类问题必用。"
            + "类型: user(偏好) / feedback(纠错) / stock(个股认知) / pattern(跨票模式)。";
    }

    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        // 写入会持久化并注入后续 system prompt，属于"改变未来行为"，必须用户确认；
        // 只读搜索自动放行。
        return readOnly && "memory_search".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        // 身份域绑定（memory-design §2.1）：user/feedback 落当前账户，其余强制 harness
        String account = run != null && run.get("account") instanceof String a && !a.isBlank()
            ? a : null;
        out.add(ToolDef.builder("memory_search")
            .description("查长期记忆（只读）：给 query 做全文检索（过往诊断的认知/纠错/模式，"
                + "回答\"之前学到了什么\"必用）；不给 query 则按 type 列出策展索引（新→旧）。")
            .param("query", "string", false, "关键词（省略=按类型列表）")
            .param("type", "string", false, "列表模式的类型：user|feedback|stock|pattern|digest（默认 user）")
            .param("limit", "integer", false, "条数（检索默认 10 上限 20；列表默认 15 上限 50）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (store == null) return "记忆服务不可用";
                String q = args != null ? args.getString("query") : null;
                Integer rawLimit = args != null ? args.getInt("limit") : null;
                if (q == null || q.isBlank()) {
                    String type = args != null ? args.getString("type") : null;
                    if (type == null || type.isBlank()) type = "user";
                    int limit = rawLimit == null ? 15 : Math.max(1, Math.min(50, rawLimit));
                    var list = store.list(type, account, limit);
                    if (list.isEmpty()) return "类型 " + type + " 暂无记忆";
                    var sb = new StringBuilder();
                    for (var m : list) {
                        sb.append("- ").append(m.key()).append(": ").append(m.title())
                          .append(" [Imp").append(m.importance()).append("]\n");
                    }
                    return sb.toString();
                }
                int limit = rawLimit == null ? 10 : Math.max(1, Math.min(20, rawLimit));
                var ranked = store.searchRanked(q, account, limit);
                if (ranked.isEmpty()) return "无匹配记忆";
                var sb = new StringBuilder();
                for (var hit : ranked) {
                    var m = hit.rec();
                    sb.append("- [").append(m.type()).append("/Imp").append(m.importance())
                      .append("/score ").append(String.format("%.2f", hit.score()))
                      .append("] ").append(m.key()).append("\n  ")
                      .append(m.content() != null && m.content().length() > 200
                          ? m.content().substring(0, 200) + "…" : m.content()).append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("memory_write")
            .description("写入长期记忆。类型: user(偏好)|feedback(纠错,含Why)|stock(个股认知)|pattern(跨票模式)。"
                + "key 语义化防碎片（同主题复用 key）。写前先用 memory_search 查重。"
                + "不要写临时行情/一次性上下文；user/feedback 需账户上下文"
                + "（心跳等无账户调用方只能写 stock/pattern）。")
            .param("type", "user|feedback|stock|pattern")
            .param("key", "语义唯一 id，如 stock_600519_batch_price")
            .param("title", "展示标题")
            .param("content", "自包含事实/认知（含 Why 和 How to apply，如果 feedback）")
            .param("importance", "integer", false, "重要性 1-10（默认 5；≥7 永久；拿不准 ≤6）")
            .param("style_tag", "string", false, "来源风格标签（value|momentum|garp|aigu）")
            .timeoutMs(5_000)
            .executor(args -> {
                if (store == null) return "记忆服务不可用";
                String type = args != null ? args.getString("type") : null;
                String key = args != null ? args.getString("key") : null;
                String title = args != null ? args.getString("title") : null;
                String content = args != null ? args.getString("content") : null;
                if (type == null || key == null || content == null || content.isBlank())
                    return "type/key/content 必填";
                if (!MemoryTypes.isValid(type)) return "未知类型: " + type + "（可选: " + MemoryTypes.CURATED + "）";
                // 身份域护栏（审计 P2-8）：无账户上下文的调用方（心跳等）不得写 user/feedback——
                // 否则非用户交互产物污染 default 的"已知用户偏好"并经 preamble 注入每次对话
                if (MemoryTypes.isAccountScoped(type) && (account == null || account.isBlank()))
                    return type + " 类型需要账户上下文（当前调用方无账户）——"
                        + "请改用 pattern/stock 类型记录跨账户经验";
                int imp = 5;
                if (args.get("importance") instanceof Number n) imp = Math.max(1, Math.min(10, n.intValue()));
                String styleTag = args.getString("style_tag");
                store.write(account, type, key.strip(), title, content, imp, styleTag);
                return "记忆已写入: [" + type + "/Imp" + imp + "] " + key.strip();
            })
            .build());
        return List.copyOf(out);
    }

    private static String accountOr(String account) {
        return account != null && !account.isBlank() ? account : "default";
    }
}
