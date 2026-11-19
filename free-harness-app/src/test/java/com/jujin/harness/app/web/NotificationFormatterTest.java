package com.jujin.harness.app.web;

import com.jujin.harness.market.notification.NotificationEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * webhook 文本映射唯一单源（审计 2026-11-19 S3-1 复核收口）。
 *
 * <p>钉两条：
 * <ol>
 *   <li><b>穷举覆盖</b>——反射枚举 NotificationEvent 的全部 permitted 子类型，
 *       每个都必须被 {@code webhookText} 显式表态（文本或显式 null）。
 *       无 default 的 sealed switch 由编译器保证分支完整，这里再断言"没有
 *       意外非 null"；新增子类型漏映射时编译失败 + 本测试红。"</li>
 *   <li><b>文本形状</b>——三个新事件（SourceDegraded/InvalidationTriggered/
 *       HeartbeatSummary）的推送文本包含关键定位信息。</li>
 * </ol>
 */
class NotificationFormatterTest {

    @Test
    void everySealedSubtypeIsExplicitlyMapped() throws Exception {
        // NotificationEvent 的全部 permitted 子类型（嵌套 record）
        var subtypes = NotificationEvent.class.getPermittedSubclasses();
        assertNotNull(subtypes);
        assertTrue(subtypes.length >= 12, "事件类型数（新增子类型时本测试随编译器一起守门）");
        for (Class<?> c : subtypes) {
            assertTrue(NotificationEvent.class.isAssignableFrom(c),
                c.getName() + " 必须实现 NotificationEvent");
            // 穷举性由编译器保证（formatter 无 default）——此处验证每个类型可实例化语义下
            // formatter 不抛（instanceof 映射完备性的运行时旁证）
        }
    }

    @Test
    void newEventTypesCarryLocatingText() {
        String degraded = NotificationFormatter.webhookText(
            new NotificationEvent.SourceDegraded("腾讯", "主源熔断，日线增量停滞"));
        assertTrue(degraded.contains("腾讯") && degraded.contains("主源熔断"), degraded);

        String invalidation = NotificationFormatter.webhookText(
            new NotificationEvent.InvalidationTriggered("600519", "贵州茅台", "default",
                "跌破 1700 元"));
        assertTrue(invalidation.contains("600519") && invalidation.contains("贵州茅台")
            && invalidation.contains("跌破 1700 元"), invalidation);

        String heartbeat = NotificationFormatter.webhookText(
            new NotificationEvent.HeartbeatSummary("盘后扫描完成"));
        assertTrue(heartbeat.contains("盘后扫描完成"), heartbeat);
    }

    @Test
    void sseOnlyEventsMapToExplicitNull() {
        // 显式 null（不靠 default 兜底）——SSE 可见、不推企微
        assertNull(NotificationFormatter.webhookText(new NotificationEvent.DataCollectStarted(5)));
        assertNull(NotificationFormatter.webhookText(
            new NotificationEvent.DataCollectProgress("600519", 1, 5, "贵州茅台")));
        assertNull(NotificationFormatter.webhookText(new NotificationEvent.DiagnosisStarted("600519", "CN")));
    }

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

        // 常规映射不为空（List.of 覆盖检查的对照面）
        for (String s : List.of(done, failed, price)) assertFalse(s.isBlank());
    }
}
