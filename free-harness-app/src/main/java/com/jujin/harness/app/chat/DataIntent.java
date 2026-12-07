package com.jujin.harness.app.chat;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 数据维护意图识别（纯函数，可测）。
 *
 * <p><b>为什么需要</b>（2026-11-20 实测）：「把 002717 的日线数据补到 2015 年」被
 * {@link IntentClassifier} 判成 DIAGNOSIS，直接进了 PM 诊断循环（get_quote → …
 * → ask_analyst），**从没调用 backfill_data**——用户要的是补数据，拿到的是诊股报告。
 *
 * <p>判据（两者都要）：
 * <ol>
 *   <li>出现数据维护动词/名词：补数据、回填、补齐、补全、补到、覆盖到、数据到哪、
 *       到什么时候、缺口、多深、历史数据、最早 …</li>
 *   <li>出现 6 位股票代码，或「全市场 / 所有股票 / 全部股票」</li>
 * </ol>
 * 只命中动词（"缺口风险"这种诊断语境）或只有代码（"分析下 600519"）都不算——留给诊断。
 */
public final class DataIntent {

    /** 维护动作词（宽口径：用户在说「把数据弄到某处」）。 */
    private static final Pattern MAINTENANCE = Pattern.compile(
        "补数据|补采|回填|补齐|补全|补到|覆盖到|覆盖到哪|数据到哪|数据到什么时候"
            + "|到什么时候|数据有多深|多深|历史数据|最早(的)?(日期|数据|那天|到)|缺(口|数据|哪几段)"
            + "|覆盖情况|数据覆盖");

    /** 全市场口径（不需要代码）。 */
    private static final Pattern WHOLE_MARKET = Pattern.compile(
        "全市场|所有股票|全部股票|整个市场|全A|全a");

    /** 6 位 A 股代码（前后不接数字，避免把日期/金额当代码）。 */
    private static final Pattern CODE = Pattern.compile("(?<!\\d)\\d{6}(?!\\d)");

    private DataIntent() {}

    /** 是否「数据维护」请求：维护词 + （代码 或 全市场）。 */
    public static boolean isDataMaintenance(String message) {
        if (message == null || message.isBlank()) return false;
        String msg = message.strip();
        if (!MAINTENANCE.matcher(msg).find()) return false;
        return CODE.matcher(msg).find() || WHOLE_MARKET.matcher(msg).find();
    }

    /** 提取第一个 6 位代码（没有则 null）——给系统提示拼一句话用。 */
    public static String firstCode(String message) {
        if (message == null) return null;
        var m = CODE.matcher(message);
        return m.find() ? m.group() : null;
    }

    /** 注入系统提示的维持指令（命中时追加一段）。 */
    static final List<String> HINT_LINES = List.of(
        "## 数据维护（本轮用户意图）",
        "用户在请求**数据维护**，不是诊股请求：",
        "1. 先用 `data_status` 看这只股票（或全市场）的数据覆盖、缺口与数据源健康"
            + "（传 code 会附路由建议）；",
        "2. 单股缺失/陈旧用 `ensure_data` 补齐（`{code, topics}`，会采集并复核）；",
        "3. 深度/全市场回填用 `backfill_data`（`{code|all, since, phases}`）；"
            + "这是异步任务且需要用户审批，触发后告知可继续对话，用 `get_job_status` 查进度；"
            + "不要假装已补，也不要改用诊断/估值绕路；",
        "4. 不要做诊断/估值/分析师问询，也不要先跑 get_quote 之类的行情工具；",
        "5. 报告结果时说清「本地到哪一天、补了什么、有没有源端无数据的段」。");

    /** 拼成一段可直接塞进 system prompt 的文本；未命中返回 null。 */
    public static String systemHint(String message) {
        if (!isDataMaintenance(message)) return null;
        return String.join("\n", HINT_LINES);
    }
}
