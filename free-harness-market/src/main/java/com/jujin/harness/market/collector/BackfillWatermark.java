package com.jujin.harness.market.collector;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * 深补水位线 — per (topic, code) 记「已<b>连续</b>覆盖到的最早日期」，任务期间持久化到
 * {@code runtime/backfill/<taskId>.json}（与 progress.json 同目录）。
 *
 * <p>价值：窗口外层 / 代码内层的倒序深补，一跑就是小时级，中途一定会断（重启、kill -9、
 * 源限流放弃）。没有水位线，重启后只能整轮重跑；有了它，重启按「已完成窗口跳过、从中断处
 * 继续」续补，不重跑已完成代码。
 *
 * <p>为什么记「最早日期」而不是布尔：窗口是一段一段往回推进的，只要记住「连续覆盖到哪儿」，
 * 比它更老的窗口都没做过、比它更新的窗口都做过——一条日期就是全量状态，天然表达"连续"，
 * 也就无法"跳过中间段"。
 *
 * <p>源端无数据（停牌/退市）记在 {@link #exceptions()}：不算成功也不算失败，水位线照常推进
 * （否则该段永远卡住），但要能在覆盖报告里如实列出来。
 */
public final class BackfillWatermark {

    private static final Logger LOG = LoggerFactory.getLogger(BackfillWatermark.class);

    public static final String TOPIC_KLINE = "kline_daily";
    public static final String TOPIC_FUNDAMENTALS = "fundamentals";

    /** topic → (code → 已连续覆盖到的最早日期)。 */
    private final Map<String, Map<String, LocalDate>> covered = new LinkedHashMap<>();
    /** topic → (code → 最近一次「源端无此段」的窗口)。 */
    private final Map<String, Map<String, String>> exceptions = new LinkedHashMap<>();
    private String taskId;
    private LocalDate since;
    private String updatedAt;

    public BackfillWatermark() {}

    /** 任务标识：同 sinceDate = 同一任务（续跑）；换 sinceDate = 新任务（新文件）。 */
    public static String taskIdFor(LocalDate since) {
        return "deep-" + since;
    }

    public static Path fileFor(Path backfillDir, LocalDate since) {
        return backfillDir.resolve(taskIdFor(since) + ".json");
    }

    public String taskId() { return taskId; }
    public LocalDate since() { return since; }

    /** 已连续覆盖到的最早日期；空 = 还没做过任何窗口。 */
    public Optional<LocalDate> coveredTo(String topic, String code) {
        var byCode = covered.get(topic);
        if (byCode == null) return Optional.empty();
        return Optional.ofNullable(byCode.get(code));
    }

    /**
     * 该代码是否已经覆盖到 {@code target}（含）。
     *
     * <p><b>一个交易日的容差</b>（2026-11-21 修，现场：重启把已补 2897 只当未补）：
     * {@code since=2019-01-01}（元旦，非交易日）时，实际能到手的最早数据是
     * <b>since 之后的第一个交易日</b> 2019-01-02；旧判定只认 {@code coveredTo <= target}，
     * 于是 2019-01-02 被判成"没覆盖到 2019-01-01"，每次重启整批重做。
     * 现在：覆盖点恰是 target 之后的第一个交易日 → 也算覆盖（幂等）。
     *
     * <p>历史水位线文件里的大量 2019-01-02 不需要改写——新判定直接识别为已覆盖。
     */
    public boolean coversTo(String topic, String code, LocalDate target) {
        return coveredTo(topic, code)
            .map(d -> covers(d, target))
            .orElse(false);
    }

    /** 覆盖判定（纯函数，可测）：直接覆盖或"覆盖点是 target 之后的首个交易日"。 */
    static boolean covers(LocalDate coveredTo, LocalDate target) {
        if (coveredTo == null || target == null) return false;
        if (!coveredTo.isAfter(target)) return true;
        // 容差只在 target 本身不是交易日时成立（元旦/周末/长假起点）；
        // target 是交易日却从次日才开始 → 缺的就是那天，必须算未覆盖
        if (com.jujin.harness.market.TradingCalendar.isTradingDay(
                target, com.jujin.harness.market.Market.CN)) {
            return false;
        }
        return coveredTo.equals(firstTradingDayAfter(target).orElse(null));
    }

    /** target 之后的第一个交易日（最多向后找 30 天，防节假日长跑）。 */
    static java.util.Optional<LocalDate> firstTradingDayAfter(LocalDate target) {
        if (target == null) return java.util.Optional.empty();
        for (int i = 1; i <= 30; i++) {
            LocalDate d = target.plusDays(i);
            if (com.jujin.harness.market.TradingCalendar.isTradingDay(
                    d, com.jujin.harness.market.Market.CN)) {
                return java.util.Optional.of(d);
            }
        }
        return java.util.Optional.empty();
    }

    /** 某一窗口完成（成功或确认源端无此段）→ 水位线推进到窗口起点（只往前推，不后退）。 */
    public void markCovered(String topic, String code, LocalDate from) {
        var byCode = covered.computeIfAbsent(topic, k -> new TreeMap<>());
        LocalDate current = byCode.get(code);
        if (current == null || from.isBefore(current)) byCode.put(code, from);
    }

    /** 源端无此段（停牌/退市/数据缺失）：水位线照常推进，但记档以便覆盖报告如实列出。 */
    public void markSegmentMissing(String topic, String code, BackfillWindow.Window window) {
        exceptions.computeIfAbsent(topic, k -> new TreeMap<>()).put(code, window.toString());
        markCovered(topic, code, window.from());
    }

    public Map<String, Map<String, String>> exceptions() { return exceptions; }

    public void setTask(String taskId, LocalDate since) {
        this.taskId = taskId;
        this.since = since;
    }

    // ── 持久化 ──────────────────────────────────────────────

    public static BackfillWatermark load(Path file, LocalDate since) {
        var wm = new BackfillWatermark();
        wm.setTask(taskIdFor(since), since);
        if (file == null || !Files.exists(file)) return wm;
        try {
            var o = JsonUtils.parseObject(Files.readString(file));
            if (o == null) return wm;
            String sinceStr = o.getString("since");
            if (sinceStr != null) wm.since = LocalDate.parse(sinceStr);
            wm.taskId = o.getString("taskId") != null ? o.getString("taskId") : wm.taskId;
            readDates(o.getObject("topics"), wm.covered);
            readStrings(o.getObject("exceptions"), wm.exceptions);
        } catch (Exception e) {
            LOG.warn("[deep] watermark unreadable ({}): {} — 从头开始", file, e.getMessage());
            wm.covered.clear();
            wm.exceptions.clear();
        }
        return wm;
    }

    public void save(Path file) {
        if (file == null) return;
        try {
            var parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            updatedAt = Instant.now().toString();
            AtomicWrite.write(file, JsonUtils.toJson(toJson()));
        } catch (Exception e) {
            LOG.warn("[deep] watermark save failed ({}): {}", file, e.getMessage());
        }
    }

    Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("taskId", taskId);
        if (since != null) m.put("since", since.toString());
        m.put("updatedAt", updatedAt);
        var topics = new LinkedHashMap<String, Object>();
        covered.forEach((topic, byCode) -> {
            var one = new LinkedHashMap<String, Object>();
            byCode.forEach((code, d) -> one.put(code, d.toString()));
            topics.put(topic, one);
        });
        m.put("topics", topics);
        var ex = new LinkedHashMap<String, Object>();
        exceptions.forEach((topic, byCode) -> ex.put(topic, new LinkedHashMap<>(byCode)));
        m.put("exceptions", ex);
        return m;
    }

    /** topics: {topic: {code: "yyyy-MM-dd"}}；坏行跳过（水位线可以退化，不能崩）。 */
    private static void readDates(JsonObject obj, Map<String, Map<String, LocalDate>> target) {
        if (obj == null) return;
        for (String topic : obj.keySet()) {
            JsonObject inner = obj.getObject(topic);
            if (inner == null) continue;
            var byCode = target.computeIfAbsent(topic, k -> new TreeMap<>());
            for (String code : inner.keySet()) {
                String v = inner.getString(code);
                if (v == null || v.isBlank()) continue;
                try {
                    byCode.put(code, LocalDate.parse(v));
                } catch (Exception ignore) {
                    // 单个坏值不影响其余水位线
                }
            }
        }
    }

    /** exceptions: {topic: {code: "window 描述"}}。 */
    private static void readStrings(JsonObject obj, Map<String, Map<String, String>> target) {
        if (obj == null) return;
        for (String topic : obj.keySet()) {
            JsonObject inner = obj.getObject(topic);
            if (inner == null) continue;
            var byCode = target.computeIfAbsent(topic, k -> new TreeMap<>());
            for (String code : inner.keySet()) {
                String v = inner.getString(code);
                if (v != null && !v.isBlank()) byCode.put(code, v);
            }
        }
    }
}
