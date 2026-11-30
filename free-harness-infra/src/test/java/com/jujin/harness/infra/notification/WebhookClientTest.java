package com.jujin.harness.infra.notification;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 双通道通知：payload 格式与未配置跳过。 */
class WebhookClientTest {

    @Test
    void unconfiguredChannelsAreSkipped() {
        var none = new WebhookClient("", null, null);
        assertFalse(none.send("hello"), "两个通道都没配置 → 不发");
        var slackOnly = new WebhookClient(" ", "https://hooks.slack.com/services/x", null);
        assertTrue(slackOnly.send("hello"), "只配 Slack 也算已派发");
    }

    @Test
    void payloadsUseChannelSpecificShapes() {
        assertEquals("{\"msgtype\":\"text\",\"text\":{\"content\":\"a\\\"b\"}}",
            WebhookClient.wecomBody("a\"b"));
        assertEquals("{\"text\":\"a\\\"b\"}", WebhookClient.slackBody("a\"b"));
    }
}
