package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 会话排队：单会话一条待执行、状态迁移、取消/清理。 */
class ChatQueueTest {

    private static ChatQueue.Item item(ChatQueue q, String sessionId, String message) {
        return new ChatQueue.Item(q.newId(), sessionId, "u", "default", message,
            List.of(), System.currentTimeMillis());
    }

    @Test
    void offerClaimsOnceAndKeepsTerminalStatus() {
        var q = new ChatQueue();
        var first = item(q, "s1", "第一条");
        assertTrue(q.offer(first));
        assertFalse(q.offer(item(q, "s1", "第二条")), "QUEUED 时同一会话只能有一条");

        var snapshot = q.status("s1");
        assertEquals(ChatQueue.State.QUEUED, snapshot.state());
        assertEquals("第一条", snapshot.preview());

        var claimed = q.claim("s1");
        assertEquals(first.queueId(), claimed.queueId());
        assertNull(q.claim("s1"), "已 RUNNING 不重复取");

        q.complete(first.queueId());
        assertEquals(ChatQueue.State.DONE, q.status("s1").state());
        assertTrue(q.offer(item(q, "s1", "第三条")), "终态可被下一条覆盖");
        assertEquals("第三条", q.status("s1").preview());
    }

    @Test
    void failAndCancelAreTerminal() {
        var q = new ChatQueue();
        var first = item(q, "s1", "会失败");
        assertTrue(q.offer(first));
        assertEquals(first.queueId(), q.claim("s1").queueId());
        q.fail(first.queueId(), "boom");
        assertEquals(ChatQueue.State.FAILED, q.status("s1").state());
        assertEquals("boom", q.status("s1").error());
        q.complete(first.queueId());
        assertEquals(ChatQueue.State.FAILED, q.status("s1").state(), "完成后不得覆盖失败");

        var second = item(q, "s1", "要取消");
        assertTrue(q.offer(second));
        q.cancel("s1");
        assertEquals(ChatQueue.State.CANCELLED, q.status("s1").state());
        assertTrue(q.cancelled(second.queueId()));
        assertNull(q.claim("s1"), "取消后不再执行");

        q.clear("s1");
        assertNull(q.status("s1"));
        assertTrue(q.cancelled(second.queueId()), "条目删除后视为取消");
    }

    @Test
    void clearRunningIsVisibleAsCancelled() {
        var q = new ChatQueue();
        var item = item(q, "s1", "执行中");
        assertTrue(q.offer(item));
        assertEquals(item.queueId(), q.claim("s1").queueId());
        q.clear("s1");
        assertNull(q.status("s1"));
        assertTrue(q.cancelled(item.queueId()), "条目删除后执行循环视为取消");
    }

    @Test
    void unknownSessionAndPreviewBounds() {
        var q = new ChatQueue();
        assertNull(q.status("missing"));
        assertNull(q.claim("missing"));
        q.cancel("missing");   // 无条目：幂等空操作

        String longMsg = "x".repeat(120);
        assertTrue(q.offer(item(q, "s2", longMsg)));
        var s = q.status("s2");
        assertEquals(81, s.preview().length(), "80 字符 + 省略号");
        assertTrue(s.preview().endsWith("…"));
    }
}
