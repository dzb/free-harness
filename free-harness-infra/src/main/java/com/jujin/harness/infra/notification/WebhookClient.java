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
 * 通知 WebHook 双通道：企业微信机器人（{@code NOTIFY_WEBHOOK_URL}）+
 * Slack Incoming Webhook（{@code SLACK_WEBHOOK_URL}）。
 *
 * <p>两个地址都可选：配置了哪个就发哪个，都没配时 {@link #send(String)} 返回 false
 * （调用方无需感知通道）。Silent on failure — never throws。
 *
 * <p>统一 HTTP 门面 {@link HttpClientFacade} 发送，无独立传输栈。
 * 通知类请求不重试（避免消息重复发送），只发一次。
 */
public final class WebhookClient {

    private final HttpClientFacade http;
    private final String wecomUrl;
    private final String slackUrl;

    @Inject
    public WebhookClient(@Symbol("${NOTIFY_WEBHOOK_URL:}") String wecomUrl,
                         @Symbol("${SLACK_WEBHOOK_URL:}") String slackUrl,
                         HttpClientFacade http) {
        this.wecomUrl = wecomUrl;
        this.slackUrl = slackUrl;
        this.http = http;
    }

    /** 兼容构造：仅企业微信通道（单测/旧装配）。 */
    public WebhookClient(String wecomUrl, HttpClientFacade http) {
        this(wecomUrl, null, http);
    }

    /**
     * 发送一条文本消息到所有已配置通道。Fire-and-forget on a virtual thread —
     * never blocks the caller。任一通道已配置即返回 true；全未配置返回 false。
     */
    public boolean send(String message) {
        boolean any = false;
        if (configured(wecomUrl)) {
            dispatch(wecomUrl, wecomBody(message));
            any = true;
        }
        if (configured(slackUrl)) {
            dispatch(slackUrl, slackBody(message));
            any = true;
        }
        return any;
    }

    private static boolean configured(String url) {
        return url != null && !url.isBlank();
    }

    private void dispatch(String url, String body) {
        Thread.ofVirtual().name("webhook-send").start(() -> doSend(url, body));
    }

    private void doSend(String url, String body) {
        try {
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

    /** 企业微信机器人 JSON。 */
    static String wecomBody(String message) {
        return "{\"msgtype\":\"text\",\"text\":{\"content\":\""
            + com.jujin.harness.market.DataUtils.escapeJson(message) + "\"}}";
    }

    /** Slack Incoming Webhook JSON。 */
    static String slackBody(String message) {
        return "{\"text\":\"" + com.jujin.harness.market.DataUtils.escapeJson(message) + "\"}";
    }
}
