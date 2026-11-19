package com.jujin.harness.infra.notification;

import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Sends plain-text messages to a WebHook URL (企业微信机器人等).
 * The {@code NOTIFY_WEBHOOK_URL} is injected by the app config provider.
 * Silent on failure — never throws.
 *
 * <p>统一 HTTP 门面 {@link HttpClientFacade} 发送，无独立传输栈。
 * 通知类请求不重试（避免消息重复发送），只发一次。
 */
public final class WebhookClient {

    private final HttpClientFacade http;
    private final String url;

    @Inject
    public WebhookClient(@Symbol("${NOTIFY_WEBHOOK_URL:}") String url,
                         HttpClientFacade http) {
        this.url = url;
        this.http = http;
    }

    /**
     * Send a text message. Fire-and-forget on a virtual thread — never blocks
     * the caller (EventBus publish path stays ordered, the 8s HTTP timeout
     * no longer stacks onto request/scheduler threads). Returns true when
     * dispatched (url configured), false when disabled. Silent on failure.
     */
    public boolean send(String message) {
        if (url == null || url.isBlank()) return false;
        Thread.ofVirtual().name("webhook-send").start(() -> doSend(message));
        return true;
    }

    private void doSend(String message) {
        try {
            // 企业微信机器人 JSON 格式
            String body = "{\"msgtype\":\"text\",\"text\":{\"content\":\""
                + com.jujin.harness.market.DataUtils.escapeJson(message) + "\"}}";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
            // 通知不重试 — 避免重复推送
            http.send(req, HttpResponse.BodyHandlers.ofString(),
                HttpClientFacade.RequestOptions.once(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // Silent — never throws
        }
    }

}
