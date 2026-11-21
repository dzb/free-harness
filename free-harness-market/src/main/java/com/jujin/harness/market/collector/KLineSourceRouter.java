package com.jujin.harness.market.collector;

import java.util.Map;

/**
 * 深补取数源路由（纯函数，可测）。
 *
 * <p><b>为什么要路由器</b>（2026-11-20）：腾讯对持续 ~2 req/s 触发滥用保护（5 分钟级封控），
 * 而深补唯一能到 2019 的源只有腾讯——需要第二个**深度**备源（东财 push2his 可回溯全史）。
 * 新浪 ~500 根、同花顺 ~420 天都太短，只能当"浅"源：深度不足的窗口绝不允许落到它们
 * （否则会"假成功"短路更深的数据）。
 *
 * <p>选源：腾讯可用 → 腾讯；腾讯被限流/禁用/健康度差 → 东财；两者都不可用 → 返回
 * {@code source=null}，调用方按既有退避等待（不改语义）。
 */
public final class KLineSourceRouter {

    public enum Source { TENCENT, EASTMONEY, TICKFLOW }

    /** 路由结果；{@code source=null} = 暂无可用深源（调用方等待）。 */
    public record Route(Source source, String reason) {
        public boolean usable() { return source != null; }
    }

    /** 源能力：是否满足"深补到底"、单次可回溯的最大根数。 */
    public record Capability(boolean deepFull, int maxBars) {}

    /** 能力声明（2019 起 ≈ 1700 根；500/420 的浅源不满足深补）。 */
    static final Map<String, Capability> CAPABILITIES = Map.of(
        "tencent", new Capability(true, 100_000),
        "eastmoney", new Capability(true, 100_000),
        "tickflow", new Capability(true, 2_000),
        "sina", new Capability(false, 500),
        "hithink", new Capability(false, 420));

    private KLineSourceRouter() {}

    /** 该源能否用于深补（回溯到 since）。 */
    public static boolean supportsDeep(String source) {
        var cap = CAPABILITIES.get(source);
        return cap != null && cap.deepFull();
    }

    /** 该源能否一次提供 {@code needBars} 根（能力不足 → 不允许兜底）。 */
    public static boolean supportsBars(String source, int needBars) {
        var cap = CAPABILITIES.get(source);
        return cap != null && cap.maxBars() >= needBars;
    }

    /**
     * 选源（优先级：腾讯 → 东财 → TickFlow；TickFlow 限额更严，只在前两者不可用时兜底）。
     *
     * @param tencentUsable   腾讯可用（未禁用、未封控、健康度达标）
     * @param eastmoneyUsable 东财可用（未连续失败/无非支持市场）
     * @param tickflowUsable  TickFlow 可用（有 key、健康度达标、所需深度 ≤2000 根）
     */
    public static Route choose(boolean tencentUsable, boolean eastmoneyUsable,
                               boolean tickflowUsable) {
        if (tencentUsable) return new Route(Source.TENCENT, null);
        if (eastmoneyUsable) return new Route(Source.EASTMONEY, "腾讯冷却/禁用");
        if (tickflowUsable) return new Route(Source.TICKFLOW, "腾讯与东财都不可用");
        return new Route(null, "腾讯/东财/TickFlow 都不可用");
    }

    /** 兼容旧签名（无 TickFlow）。 */
    public static Route choose(boolean tencentUsable, boolean eastmoneyUsable) {
        return choose(tencentUsable, eastmoneyUsable, false);
    }

    /** 运维强制源（{@code collect.backfill.source}：tencent|eastmoney|tickflow）：
     *  指定且该源自身可用时直接用它（用于验收"只走某一路"）；非法值忽略。 */
    public static Route force(String source, boolean tencentUsable, boolean eastmoneyUsable,
                              boolean tickflowUsable) {
        if (source == null || source.isBlank()) return null;
        return switch (source.strip().toLowerCase(java.util.Locale.ROOT)) {
            case "tencent" -> tencentUsable ? new Route(Source.TENCENT, "运维强制（collect.backfill.source）") : null;
            case "eastmoney" -> eastmoneyUsable ? new Route(Source.EASTMONEY, "运维强制（collect.backfill.source）") : null;
            case "tickflow" -> tickflowUsable ? new Route(Source.TICKFLOW, "运维强制（collect.backfill.source）") : null;
            default -> null;
        };
    }
}
