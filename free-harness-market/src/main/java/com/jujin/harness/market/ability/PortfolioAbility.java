package com.jujin.harness.market.ability;

import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.service.AlertService;
import com.jujin.harness.agent.tool.ToolDef;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * 组合能力 — 持仓/成交/现金/自选/预警。
 *
 * <p>审批（autoAllow 覆写）：读全部放行；自选增删与预警增删是<b>用户本人会话里的
 * 低风险写操作</b>，显式放行；持仓成交（record_trade）故意不做成工具——真金白银
 * 的动作必须走显式审批/专用界面，绝不在对话里静默发生。
 *
 * <p>账户维度：chat 场景用缺省账户（{@link AccountStore#DEFAULT_ID}）；
 * 多账户管理走 /api/accounts 面，不进对话工具。
 */
public final class PortfolioAbility implements Ability {

    private final AccountStore accounts;
    private final AlertService alerts;
    private final com.jujin.harness.market.service.StockInfoIndex stockIndex;

    @com.jujin.freeway.ioc.annotation.Inject
    public PortfolioAbility(AccountStore accounts, AlertService alerts,
                            com.jujin.harness.market.service.StockInfoIndex stockIndex) {
        this.accounts = accounts;
        this.alerts = alerts;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "portfolio"; }

    @Override public String title() { return "持仓与自选"; }

    @Override public String whenToUse() {
        return "查询持仓/成交记录/现金/自选列表，增删自选股，设置或移除价格预警。"
            + "涉及\"我的持仓\"\"加个自选\"\"到价提醒\"时用。买入卖出不能在对话里执行。";
    }

    /** 读放行；自选/预警写显式放行（低风险、用户本人意图）；成交不在工具面。 */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        if (readOnly) return true;
        return toolName.startsWith("watchlist_") || toolName.startsWith("alert_");
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        String acct = AccountStore.DEFAULT_ID;

        out.add(ToolDef.builder("get_portfolio")
            .description("查询当前持仓（各股数量/成本）、现金余额与最近成交记录。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (accounts == null) return "账户存储不可用";
                var sb = new StringBuilder();
                BigDecimal cash = accounts.cashOf(acct);
                sb.append("现金: ").append(cash == null ? "0" : cash.toPlainString()).append('\n');
                var lots = accounts.holdings(acct);
                if (lots.isEmpty()) {
                    sb.append("持仓: 无\n");
                } else {
                    sb.append("持仓:\n");
                    for (var lot : lots)
                        sb.append("- ").append(lot.code()).append(' ').append(lot.name())
                          .append("  ").append(lot.shares()).append("股 @ ")
                          .append(lot.costBasis().toPlainString()).append('\n');
                }
                var trades = accounts.trades(acct, 10);
                if (!trades.isEmpty()) {
                    sb.append("最近成交（10 条内）:\n");
                    for (var t : trades)
                        sb.append("- ").append(t.date()).append(' ').append(t.decision())
                          .append(' ').append(t.code()).append(' ').append(t.name())
                          .append(' ').append(t.shares()).append("股 @ ")
                          .append(t.price()).append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("list_watchlist")
            .description("列出当前自选股（代码+名称）。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (accounts == null) return "账户存储不可用";
                var codes = accounts.watchlist(acct);
                if (codes.isEmpty()) return "自选为空";
                var sb = new StringBuilder("自选（").append(codes.size()).append(" 只）:\n");
                for (String c : codes) {
                    var id = stockName(c);
                    sb.append("- ").append(c);
                    if (id != null) sb.append(' ').append(id);
                    sb.append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("watchlist_add")
            .description("把股票加入自选。可一次多只，逗号分隔。仅当用户本轮明确要求时调用；立即生效，无二次确认。")
            .param("codes", "6 位代码，逗号分隔（如 600519,000858）")
            .timeoutMs(5_000)
            .executor(args -> {
                String raw = args != null ? args.getString("codes") : null;
                var codes = normalize(raw);
                if (codes.isEmpty()) return "codes 缺失或均非法（需 6 位 A 股代码）";
                if (accounts == null) return "账户存储不可用";
                accounts.watchlistAdd(acct, codes);
                return "已加入自选: " + String.join(", ", codes);
            })
            .build());
        out.add(ToolDef.builder("watchlist_remove")
            .description("把股票移出自选。可一次多只，逗号分隔。")
            .param("codes", "6 位代码，逗号分隔")
            .timeoutMs(5_000)
            .executor(args -> {
                String raw = args != null ? args.getString("codes") : null;
                var codes = normalize(raw);
                if (codes.isEmpty()) return "codes 缺失或均非法";
                if (accounts == null) return "账户存储不可用";
                accounts.watchlistRemove(acct, codes);
                return "已移出自选: " + String.join(", ", codes);
            })
            .build());
        out.add(ToolDef.builder("list_alerts")
            .description("列出当前全部价格预警。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (alerts == null) return "预警服务不可用";
                var list = alerts.list();
                if (list.isEmpty()) return "无预警";
                var sb = new StringBuilder("预警（").append(list.size()).append(" 条）:\n");
                for (var a : list)
                    sb.append("- ").append(a.code()).append(' ').append(a.name())
                      .append(" 目标 ").append(a.targetPrice().toPlainString())
                      .append(" 方向 ").append(a.direction()).append('\n');
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("alert_add")
            .description("设置价格预警：股价到达目标价时提醒。direction: above(升破)|below(跌破)。")
            .param("code", "6 位股票代码")
            .param("target_price", "目标价")
            .param("direction", "above|below")
            .timeoutMs(5_000)
            .executor(args -> {
                if (alerts == null) return "预警服务不可用";
                String code = args != null ? args.getString("code") : null;
                String price = args != null ? args.getString("target_price") : null;
                String dir = args != null ? args.getString("direction") : null;
                if (code == null || price == null || dir == null) return "参数缺失";
                String norm = TickerNormalizer.normalize(
                    code.trim(), com.jujin.harness.market.Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                try {
                    BigDecimal target = new BigDecimal(price.trim());
                    alerts.add(norm, stockName(norm) != null ? stockName(norm) : norm,
                        target, dir.strip().toLowerCase());
                    return "预警已设置: " + norm + " " + ("above".equalsIgnoreCase(dir) ? "升破" : "跌破")
                        + " " + target.toPlainString();
                } catch (NumberFormatException e) {
                    return "非法价格: " + price;
                }
            })
            .build());
        out.add(ToolDef.builder("alert_remove")
            .description("移除该股票的**全部**价格预警（按 code 全删，不是删单条）。仅当用户明确要求时调用；不可撤销。")
            .param("code", "6 位股票代码")
            .timeoutMs(5_000)
            .executor(args -> {
                if (alerts == null) return "预警服务不可用";
                String code = args != null ? args.getString("code") : null;
                if (code == null) return "code 缺失";
                String norm = TickerNormalizer.normalize(
                    code.trim(), com.jujin.harness.market.Market.CN);
                if (norm.isEmpty()) return "非法代码: " + code;
                alerts.remove(norm);
                return "预警已移除: " + norm;
            })
            .build());
        return List.copyOf(out);
    }

    /** 股票名（查得到就带名字，查不到返回 null）。 */
    private String stockName(String code) {
        var id = stockIndex != null ? stockIndex.getIdentity(code) : null;
        return id != null ? id.name() : null;
    }

    private static List<String> normalize(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String part : raw.split("[,，;；\\s]+")) {
            String norm = TickerNormalizer.normalize(
                part.trim(), com.jujin.harness.market.Market.CN);
            if (!norm.isEmpty() && !out.contains(norm)) out.add(norm);
        }
        return out;
    }
}
