package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** HITL 挂起单的原子消费：同一 toolCallId 只能被恢复一次。 */
class ChatHitlStoreTest {

    @TempDir
    Path dir;

    @Test
    void takeIsAtomicAndSecondTakeReturnsNull() {
        var store = new ChatHitlStore(dir.resolve("hitl-pending.json"));
        var pending = new ChatHitlStore.Pending(
            "s1", "call-1", "memory_write", "{\"k\":\"v\"}", "needs approval",
            null, null, null, Instant.now().toString());

        store.put(pending);
        assertSame(pending, store.take("call-1"), "首次领取成功");
        assertNull(store.take("call-1"), "第二次领取必须为空（防双执行）");
        assertNull(store.get("call-1"));
    }
}
