package com.jujin.agent.data;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Sends plain-text messages to a WebHook URL (企业微信机器人等).
 * Reads {@code NOTIFY_WEBHOOK_URL} from system property / env var.
 * Silent on failure — never throws.
 */
public final class WebhookClient {

    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5)).build();

    private WebhookClient() {}

    public static String url() {
        return System.getProperty("NOTIFY_WEBHOOK_URL",
            System.getenv("NOTIFY_WEBHOOK_URL"));
    }

    /** Send a text message. Returns true on success. */
    public static boolean send(String message) {
        String url = url();
        if (url == null || url.isBlank()) return false;
        try {
            // 企业微信机器人 JSON 格式
            String body = "{\"msgtype\":\"text\",\"text\":{\"content\":\""
                + escape(message) + "\"}}";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
            var resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            return resp.statusCode() == 200;
        } catch (Exception e) {
            return false;
        }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
    }
}
