package com.jujin.harness.app.web;

import com.jujin.harness.market.notification.NotificationEvent;

/**
 * 事件 → webhook 文本的<b>唯一映射</b>（审计 2026-11-19 S3-1 复核收口）。
 *
 * <p>此前映射内联在 EventStreamModule 的 lambda 里且带 {@code default -> null}——
 * 新增 {@link NotificationEvent} 子类型时两处 switch（toSse / webhook 文本）都要改，
 * 而 default 让遗漏无法被编译器发现（静默没有 webhook 通知）。
 * 现在抽出独立 formatter：<b>无 default 的穷举 switch</b>——新增子类型而不在本类
 * 加分支会直接编译失败；无 webhook 文本的事件<b>显式 {@code return null}</b>
 * （SSE-only：事件流可见，不推企微）。
 *
 * <p>SSE 形状映射仍在 {@code NotificationEvent.toSse()}（事件自己的输出契约，
 * sealed 穷举同样受编译器保护）；本类只管 webhook 文本——两个 owner 变成
 * 两个各自穷举、职责分明的映射。
 */
public final class NotificationFormatter {

    private NotificationFormatter() {}

    /**
     * 事件对应的 webhook 推送文本；{@code null} = 该事件只进 SSE、不推企微。
     * sealed 穷举（无 default）——新增事件子类型必须在此显式表态。
     */
    public static String webhookText(NotificationEvent event) {
        return switch (event) {
            // ── 有 webhook 文本的事件 ──
            case NotificationEvent.DiagnosisDone d -> "诊股完成: " + d.code()
                + " " + d.decision() + " (" + d.confidence() + "%)";
            case NotificationEvent.DiagnosisFailed f -> "诊股失败: " + f.code()
                + " — " + f.error();
            case NotificationEvent.DataCollectDone d -> "数据采集: " + d.collected() + " 条";
            case NotificationEvent.DataCollectFailed f -> "采集失败: " + f.error();
            case NotificationEvent.FreshnessAlert a -> "数据新鲜度: " + a.code()
                + " 最新K线: " + a.latestDate();
            case NotificationEvent.PriceAlert a -> "价格预警: " + a.name()
                + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice().toString();
            case NotificationEvent.SourceDegraded s -> "⚠️ free-harness 数据采集："
                + s.source() + " " + s.detail();
            case NotificationEvent.InvalidationTriggered t -> "⚠️ 失效条件应验 ["
                + t.code() + " " + t.name() + "]：" + t.detail();
            case NotificationEvent.HeartbeatSummary h -> "📋 " + h.summary();

            // ── SSE-only（显式 null——不靠 default 兜底）──
            case NotificationEvent.DataCollectStarted s -> null;
            case NotificationEvent.DataCollectProgress p -> null;
            case NotificationEvent.DiagnosisStarted s -> null;
        };
    }
}
