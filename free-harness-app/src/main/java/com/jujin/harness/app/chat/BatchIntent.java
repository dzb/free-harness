package com.jujin.harness.app.chat;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 批量分析意图（纯函数，可测）——与 {@link DataIntent} 同风格。
 *
 * <p><b>为什么需要</b>（2026-11-20 实测）：用户说「把自选股批量分析一下，给点建议」，
 * {@link IntentClassifier} 的推荐词（"建议"）先命中 → {@code STOCK_RECOMMENDATION} →
 * {@code ChatAgent.handleRecommendation} → 无画像直接回「您还没有设置投资画像」，
 * **{@code batch_analyze} 从未被调用**（后端无该工具记录）。
 *
 * <p>判据：出现批量动作词（批量分析/批量诊断/全部自选/自选股都/逐个分析/批量跑/
 * 全部分析一遍）。命中即走 agent 工具循环，由模型调用 {@code batch_analyze}；
 * 单个代码/单只问法不受影响。
 */
public final class BatchIntent {

    /** 批量动作词（宽口径：用户在说「对一批股票做分析」）。 */
    private static final Pattern BATCH = Pattern.compile(
        "批量分析|批量诊断|批量跑|全部自选|自选股都|自选都|逐个分析|全部分析一遍|全部诊断一遍");

    private BatchIntent() {}

    /** 是否「批量分析自选」请求。 */
    public static boolean isBatchAnalysis(String message) {
        if (message == null || message.isBlank()) return false;
        return BATCH.matcher(message.strip()).find();
    }

    /** 注入系统提示的指令（命中时追加一段）。 */
    static final List<String> HINT_LINES = List.of(
        "## 批量分析（本轮用户意图）",
        "用户在请求**批量分析自选股**，不是单只诊断、也不是推荐股票：",
        "1. 直接调用 `batch_analyze`（默认异步，立即返回 running/dryRun）；不要逐只调用 run_diagnosis；",
        "2. 回答里说明：会跳过今日已诊断过的股票（skippedToday），以及待跑只数（wouldRunCount）；",
        "3. 进度与最近结果用 `get_batch_status` 查；不要因为\"没有投资画像\"而拒绝。");

    /** 拼成一段可直接塞进 system prompt 的文本；未命中返回 null。 */
    public static String systemHint(String message) {
        if (!isBatchAnalysis(message)) return null;
        return String.join("\n", HINT_LINES);
    }
}
