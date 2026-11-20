package com.jujin.harness.app.chat;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 自选股问法（纯函数，可测）。
 *
 * <p><b>为什么需要</b>（2026-11-20 实测）：「帮我把自选股列出来」含「选股」，
 * {@link IntentClassifier} 的推荐判定先命中 → {@code STOCK_RECOMMENDATION} →
 * 无画像时直接回「您还没有设置投资画像」，绕开了 `list_watchlist` /
 * `watchlist_add` / `watchlist_remove` 这组工具。
 *
 * <p>判据：含「自选」且**不含**明确推荐词（推荐/买什么/选股建议/值得买）→ 走 agent 循环；
 * 明确要推荐（"推荐几只自选股"）仍归推荐流程。批量分析说法归 {@link BatchIntent}，不在此列。
 */
public final class WatchlistIntent {

    /** 自选口径。 */
    private static final Pattern WATCHLIST = Pattern.compile("自选");

    /** 明确推荐词——出现即说明用户要的是推荐，而不是自选管理。 */
    private static final Pattern EXPLICIT_RECOMMEND = Pattern.compile("推荐|买什么|选股建议|值得买");

    private WatchlistIntent() {}

    /** 是否「自选股管理/列举」请求（且不是推荐、不是批量分析）。 */
    public static boolean isWatchlistRequest(String message) {
        if (message == null || message.isBlank()) return false;
        String msg = message.strip();
        if (!WATCHLIST.matcher(msg).find()) return false;
        if (EXPLICIT_RECOMMEND.matcher(msg).find()) return false;
        return !BatchIntent.isBatchAnalysis(msg);
    }

    /** 注入系统提示的指令（命中时追加一段）。 */
    static final List<String> HINT_LINES = List.of(
        "## 自选股（本轮用户意图）",
        "用户在问/管理自选股：",
        "1. 列出用 `list_watchlist`；新增用 `watchlist_add`，删除用 `watchlist_remove`；",
        "2. 不要给推荐/选股建议，也不要要求设置投资画像。");

    /** 拼成一段可直接塞进 system prompt 的文本；未命中返回 null。 */
    public static String systemHint(String message) {
        if (!isWatchlistRequest(message)) return null;
        return String.join("\n", HINT_LINES);
    }
}
