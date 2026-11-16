package com.jujin.harness.market.ability;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.store.InvalidationTracker;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;

/**
 * 假设验证能力 — 把诊断结论的"失效条件账本"作为 agent 可查可结的工具面
 * （路线 B 阶段 3 的消费端；2026-11-07 审计后落 data/db——依赖全在 data，
 * 与 {@link PortfolioAbility} 同例，原驻 app/analysis 属历史惯性）。
 *
 * <p>典型对话：<br>
 * "我之前诊的 600519 判断还成立吗？" → {@code list_invalidations(code)}<br>
 * "批价已经跌破前低，上次判断错了" → {@code settle_invalidation(id, invalidated, 理由)}
 *
 * <p>结案是写操作但语义安全（只改账本标注，不动资金），显式放行。
 */
public final class InvalidationAbility implements Ability {

    private final InvalidationTracker tracker;

    @com.jujin.freeway.ioc.annotation.Inject
    public InvalidationAbility(InvalidationTracker tracker) {
        this.tracker = tracker;
    }

    @Override public String id() { return "invalidation"; }

    @Override public String title() { return "判断验证账本"; }

    @Override public String whenToUse() {
        return "回看历史诊断判断是否仍成立：列出待复核的失效条件、查某股的验证单、"
            + "在条件应验/窗口内未应验时结案。回答\"上次判断后来对了吗\"用它，不要凭记忆。";
    }

    /** 结案标注是安全的账本写（不动资金），显式放行。 */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        return true;
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("list_invalidations")
            .description("列出待复核的失效条件验证单（新→旧）；给 code 则只看该股全部历史验证单。")
            .param("code", "6 位股票代码（可选；缺省列全部待复核）", false)
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (tracker == null) return "验证账本不可用";
                String code = args != null ? args.getString("code") : null;
                var list = code != null && !code.isBlank()
                    ? tracker.byCode(norm(code), 10)
                    : tracker.pending(15);
                if (list.isEmpty()) return code != null && !code.isBlank()
                    ? "该股暂无验证单" : "暂无待复核的验证单";
                var sb = new StringBuilder();
                for (var t : list) {
                    sb.append("#").append(t.id()).append(' ').append(t.code())
                      .append(' ').append(t.name())
                      .append(" [").append(t.decision()).append(" 置信").append(t.confidence()).append("%]")
                      .append(" 到期 ").append(t.dueDate())
                      .append(" 状态 ").append(t.verdict()).append('\n');
                    sb.append("   失效条件: ").append(t.invalidation()).append('\n');
                    if (t.note() != null && !t.note().isBlank())
                        sb.append("   备注: ").append(t.note()).append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("settle_invalidation")
            .description("结案一张验证单：invalidated（条件应验=原判断失效）/ "
                + "held（窗口内未失效=判断得到支持）/ closed（作废）。附一句依据。"
                + "不可撤销——调用前先用 list_invalidations 核对 id，"
                + "证据不足（未核验行情/新闻）不要结案。")
            .param("id", "integer", true, "验证单 id（list_invalidations 返回的 #N）")
            .param("verdict", "invalidated|held|closed")
            .param("note", "结案依据（一句话）", false)
            .timeoutMs(5_000)
            .executor(args -> {
                if (tracker == null) return "验证账本不可用";
                Object raw = args != null ? args.get("id") : null;
                long id;
                try {
                    id = raw instanceof Number n ? n.longValue()
                        : Long.parseLong(String.valueOf(raw));
                } catch (Exception e) {
                    return "id 参数非法";
                }
                String verdict = args.getString("verdict");
                String note = args.getString("note");
                try {
                    boolean ok = tracker.settle(id, verdict, note);
                    return ok ? "验证单 #" + id + " 已结案: " + verdict
                        : "验证单 #" + id + " 不存在或已结案";
                } catch (IllegalArgumentException e) {
                    return e.getMessage();
                }
            })
            .build());
        return List.copyOf(out);
    }

    private static String norm(String code) {
        String n = com.jujin.harness.market.TickerNormalizer.normalize(
            code.trim(), com.jujin.harness.market.Market.CN);
        return n.isEmpty() ? code.trim() : n;
    }
}
