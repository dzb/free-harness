package com.jujin.harness.app.web;

import com.jujin.harness.market.notification.NotificationEvent;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * webhook 文本映射唯一单源（审计 2026-11-19 S3-1 复核收口 + 复核修正）。
 *
 * <p>两层守门：
 * <ol>
 *   <li><b>编译期</b>——{@link NotificationFormatter#webhookText} 是无 default 的
 *       sealed 穷举 switch：新增事件子类型不加分支直接编译失败（真正的穷举保证）；</li>
 *   <li><b>测试期</b>——本类的<b>逐事件映射表</b>：对全部 permitted 子类型各构造一个
 *       实例、实际调用 webhookText、逐条断言"有文本（含定位信息）或显式 null"。
 *       表本身用 getPermittedSubclasses 校验覆盖完整——新增子类型漏登记也会红。</li>
 * </ol>
 * 此前有个名为"穷举"的测试只断言 permitted 列表存在——测试名承诺了编译器之外
 * 的东西，已改为真实的逐事件调用表。
 */
class NotificationFormatterTest {

    /** 逐事件映射表：每个 sealed 子类型一行——样本构造器 + 是否有 webhook 文本 + 文本须含关键词。 */
    private static List<Expectation> table() {
        return List.of(
            new Expectation("DataCollectStarted", () -> new NotificationEvent.DataCollectStarted(5),
                false, null),
            new Expectation("DataCollectProgress", () -> new NotificationEvent.DataCollectProgress(
                "600519", 1, 5, "贵州茅台"), false, null),
            new Expectation("DataCollectDone", () -> new NotificationEvent.DataCollectDone(3, 5),
                true, "数据采集"),
            new Expectation("DataCollectFailed", () -> new NotificationEvent.DataCollectFailed("行情不可得"),
                true, "采集失败"),
            new Expectation("DiagnosisStarted", () -> new NotificationEvent.DiagnosisStarted("600519", "CN"),
                false, null),
            new Expectation("DiagnosisDone", () -> new NotificationEvent.DiagnosisDone(
                "600519", "CN", "HOLD", 62, 30), true, "诊股完成"),
            new Expectation("DiagnosisFailed", () -> new NotificationEvent.DiagnosisFailed("600519", "行情不可得"),
                true, "诊股失败"),
            new Expectation("FreshnessAlert", () -> new NotificationEvent.FreshnessAlert("600519", "2026-11-19"),
                true, "数据新鲜度"),
            new Expectation("PriceAlert", () -> new NotificationEvent.PriceAlert(
                "600519", "贵州茅台", "跌破", new java.math.BigDecimal("1700"), "预警: 测试"),
                true, "价格预警"),
            new Expectation("SourceDegraded", () -> new NotificationEvent.SourceDegraded(
                "腾讯", "主源熔断，日线增量停滞"), true, "腾讯"),
            new Expectation("InvalidationTriggered", () -> new NotificationEvent.InvalidationTriggered(
                "600519", "贵州茅台", "default", "跌破 1700 元"), true, "600519"),
            new Expectation("HeartbeatSummary", () -> new NotificationEvent.HeartbeatSummary("盘后扫描完成"),
                true, "盘后扫描完成"));
    }

    private record Expectation(String name, Supplier<NotificationEvent> sample,
                               boolean hasText, String mustContain) {}

    @Test
    void everySealedSubtypeHasExplicitMapping() {
        // ① 表覆盖完整性：映射表必须恰好登记全部 permitted 子类型
        //   （新增子类型 → 编译器先红 formatter；漏登记表 → 这里红）
        var permitted = new HashSet<>();
        for (Class<?> c : NotificationEvent.class.getPermittedSubclasses()) {
            permitted.add(c.getSimpleName());
        }
        var tableNames = new HashSet<>();
        for (var e : table()) tableNames.add(e.name());
        assertEquals(permitted, tableNames,
            "映射表必须覆盖全部 sealed 子类型——新增子类型请同时登记（缺: "
                + permitted.stream().filter(n -> !tableNames.contains(n)).toList()
                + "，多: " + tableNames.stream().filter(n -> !permitted.contains(n)).toList() + "）");

        // ② 逐事件实际调用：有文本（含定位信息）或显式 null——每个子类型都被真实执行
        for (var e : table()) {
            String text = NotificationFormatter.webhookText(e.sample().get());
            if (e.hasText()) {
                assertNotNull(text, e.name() + " 应有 webhook 文本");
                assertFalse(text.isBlank(), e.name() + " 文本不得为空");
                assertTrue(text.contains(e.mustContain()),
                    e.name() + " 文本须含定位信息 [" + e.mustContain() + "]：" + text);
            } else {
                assertNull(text, e.name() + " 是 SSE-only 事件，必须显式 return null（不靠 default 兜底）");
            }
        }
    }

    /** 三个 S3-1 新事件的文本形状（定位信息完整——推送侧可独立读懂）。 */
    @Test
    void newEventTypesCarryLocatingText() {
        String degraded = NotificationFormatter.webhookText(
            new NotificationEvent.SourceDegraded("腾讯", "主源熔断，日线增量停滞"));
        assertTrue(degraded.contains("腾讯") && degraded.contains("主源熔断"), degraded);

        String invalidation = NotificationFormatter.webhookText(
            new NotificationEvent.InvalidationTriggered("600519", "贵州茅台", "default",
                "失效条件应验：跌破 1700 元 —— 账户 default 当前持有，请复核（原决策 HOLD）"));
        assertTrue(invalidation.contains("600519") && invalidation.contains("贵州茅台")
            && invalidation.contains("跌破 1700 元"), invalidation);
        // account 字段经 detail 传递（ExperienceLoop 组装时已内嵌"账户 X 当前持有"），
        // formatter 不重复拼——断言与真实信息流一致

        String heartbeat = NotificationFormatter.webhookText(
            new NotificationEvent.HeartbeatSummary("盘后扫描完成"));
        assertTrue(heartbeat.contains("盘后扫描完成"), heartbeat);
    }

    /** 既有事件的文本形状回归（Da/dFa/Pr 三类关键字段不丢）。 */
    @Test
    void existingWebhookTextsKeepShape() {
        String done = NotificationFormatter.webhookText(
            new NotificationEvent.DiagnosisDone("600519", "CN", "HOLD", 62, 30));
        assertTrue(done.contains("诊股完成") && done.contains("600519")
            && done.contains("HOLD") && done.contains("62"), done);

        String failed = NotificationFormatter.webhookText(
            new NotificationEvent.DiagnosisFailed("600519", "行情不可得"));
        assertTrue(failed.contains("诊股失败") && failed.contains("行情不可得"), failed);

        String price = NotificationFormatter.webhookText(new NotificationEvent.PriceAlert(
            "600519", "贵州茅台", "跌破", new java.math.BigDecimal("1700"), "预警: 测试"));
        assertTrue(price.contains("价格预警") && price.contains("1700"), price);
    }
}
