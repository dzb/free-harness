package com.jujin.harness.app.acp;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ACP 会话注册表：映射/移除/busy/cancel 标志。 */
class AcpSessionTest {

    @Test
    void putGetRemove() {
        var registry = new AcpSessionRegistry();
        var s = new AcpSessionRegistry.Session("acp-1", "chat-1", "/tmp");
        registry.put(s);
        assertEquals(1, registry.size());
        assertSame(s, registry.get("acp-1"));
        assertSame(s, registry.remove("acp-1"));
        assertNull(registry.get("acp-1"));
        assertEquals(0, registry.size());
        assertNull(registry.get(null));
    }

    @Test
    void busyAndCancelFlags() {
        var s = new AcpSessionRegistry.Session("acp-1", "chat-1", "/tmp");
        assertTrue(s.busy.compareAndSet(false, true));
        assertFalse(s.busy.compareAndSet(false, true), "并发 prompt 必须抢锁失败");
        assertFalse(s.cancelled.get());
        s.cancelled.set(true);
        assertTrue(s.cancelled.get());
    }
}
