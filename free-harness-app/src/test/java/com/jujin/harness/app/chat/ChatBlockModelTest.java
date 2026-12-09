package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * block delta 模型 — 块回放策略、v2 落盘往返、v1 兼容、sidecar 存取。
 */
class ChatBlockModelTest {

    private static final String TEXT = "现价约 1435 元";

    private static List<MessageBlock> sampleBlocks() {
        return List.of(
            new MessageBlock.Thinking("先查行情", "sig-1"),
            new MessageBlock.ToolUse("call_1", "get_quote", "{\"code\":\"600519\"}"),
            new MessageBlock.ToolResult("call_1", "get_quote", "1435.26 +1.77%", "abc123.txt"),
            new MessageBlock.Text(TEXT));
    }

    @Test
    void replayDefaultsIncludeToolsExcludeThinking() {
        var p = ChatReplayPolicy.defaults();
        String rendered = p.render(sampleBlocks(), 2000);
        assertTrue(rendered.contains("⇢ 调用 get_quote"), "工具调用应回放: " + rendered);
        assertTrue(rendered.contains("⇠ get_quote → 1435.26"), "工具结果摘要应回放: " + rendered);
        assertTrue(rendered.contains(TEXT), "正文应回放");
        assertFalse(rendered.contains("先查行情"), "思考默认不回放（省 token）");
    }

    @Test
    void replayCanIncludeThinking() {
        var p = new ChatReplayPolicy(true, true, true, 1500, 8000);
        assertTrue(p.render(sampleBlocks(), 2000).contains("先查行情"));
    }

    @Test
    void replayRespectsBudget() {
        var p = ChatReplayPolicy.defaults();
        String rendered = p.render(sampleBlocks(), 20);
        assertTrue(rendered.length() <= 21, "超出预算应截断: " + rendered.length());
    }

    @Test
    void replayFinalKeepsOnlyTextAndAttachment() {
        List<MessageBlock> blocks = List.of(
            new MessageBlock.ToolUse("c1", "get_quote", "{}"),
            new MessageBlock.ToolResult("c1", "get_quote", "1435", "ref.txt"),
            new MessageBlock.Text("结论"),
            new MessageBlock.Attachment("report.pdf", "a1", "pdf"));
        String rendered = ChatReplayPolicy.defaults()
            .render(blocks, 2000, ChatReplayPolicy.Detail.FINAL, null);
        assertTrue(rendered.contains("结论"));
        assertTrue(rendered.contains("report.pdf"));
        assertFalse(rendered.contains("⇢"), "FINAL 不回放工具调用: " + rendered);
        assertFalse(rendered.contains("⇠"), "FINAL 不回放工具结果: " + rendered);
    }

    @Test
    void replayFullUsesDetailLoaderAndFallsBack() {
        var p = ChatReplayPolicy.defaults();
        String full = p.render(sampleBlocks(), 2000, ChatReplayPolicy.Detail.FULL,
            ref -> "abc123.txt".equals(ref) ? "FULL-TOOL-OUTPUT" : null);
        assertTrue(full.contains("FULL-TOOL-OUTPUT"), full);
        assertFalse(full.contains("1435.26"), "有全文时不再用摘要");

        String fallback = p.render(sampleBlocks(), 2000, ChatReplayPolicy.Detail.FULL, ref -> null);
        assertTrue(fallback.contains("1435.26 +1.77%"), fallback);
    }

    @Test
    void historyPolicyTiersByDistance() {
        var p = new ChatHistoryPolicy(6, 2, 2, 1500, 3000, 2000, 1500, 8000);
        assertEquals(ChatReplayPolicy.Detail.FULL, p.detailFor(0));
        assertEquals(ChatReplayPolicy.Detail.FULL, p.detailFor(1));
        assertEquals(ChatReplayPolicy.Detail.DIGEST, p.detailFor(2));
        assertEquals(ChatReplayPolicy.Detail.DIGEST, p.detailFor(3));
        assertEquals(ChatReplayPolicy.Detail.FINAL, p.detailFor(4));
        assertEquals(3000, p.roundBudget(ChatReplayPolicy.Detail.FULL));
        assertEquals(2000, p.roundBudget(ChatReplayPolicy.Detail.DIGEST));
        assertEquals(1500, p.roundBudget(ChatReplayPolicy.Detail.FINAL));
    }

    @Test
    void messageContentProjectsToTextBlocks() {
        var m = ChatMessage.assistantOf(sampleBlocks());
        assertEquals(TEXT, m.content(), "content 应是所有 Text 块的投影");
        assertTrue(m.hasBlocks());
        assertEquals(4, m.blocks().size());
    }

    @Test
    void v1MessageHasNoBlocks() {
        var m = new ChatMessage(ChatMessage.Role.ASSISTANT, "旧消息", LocalDateTime.now());
        assertFalse(m.hasBlocks());
        assertEquals("旧消息", m.content());
    }

    @Test
    void sessionRoundTripPreservesBlocks(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        try {
            var store = new ChatSessionStore(true);
            String sid = store.getOrCreateSession("blockUser");
            store.addMessage(sid, ChatMessage.user("600519 多少钱"));
            store.addMessage(sid, ChatMessage.assistantOf(sampleBlocks()));

            // 模拟重启：全新实例从 v2 文件恢复
            var store2 = new ChatSessionStore(true);
            var msgs = store2.getMessages(sid);
            assertEquals(2, msgs.size());
            var assistant = msgs.get(1);
            assertTrue(assistant.hasBlocks(), "v2 恢复后应保留块序列");
            assertEquals(4, assistant.blocks().size());
            assertTrue(assistant.blocks().stream()
                .anyMatch(b -> b instanceof MessageBlock.ToolResult r
                    && "get_quote".equals(r.name()) && "abc123.txt".equals(r.detailRef())));
        } finally {
            System.clearProperty("harness.data.dir");
        }
    }

    @Test
    void v1FileStillLoads(@TempDir Path dir) throws Exception {
        System.setProperty("harness.data.dir", dir.toString());
        try {
            Path sessions = dir.resolve("sessions");
            java.nio.file.Files.createDirectories(sessions);
            // v1 格式：裸消息数组
            java.nio.file.Files.writeString(sessions.resolve("sess_v1.json"), """
                [{"role":"USER","content":"旧问题","timestamp":"2026-11-01T10:00:00"},
                 {"role":"ASSISTANT","content":"旧回答","timestamp":"2026-11-01T10:00:05"}]
                """);
            var store = new ChatSessionStore(true);
            var msgs = store.getMessages("sess_v1");
            assertEquals(2, msgs.size());
            assertEquals("旧回答", msgs.get(1).content());
            assertFalse(msgs.get(1).hasBlocks(), "v1 消息无块，回放回落 content");
        } finally {
            System.clearProperty("harness.data.dir");
        }
    }

    @Test
    void blockStoreRoundTripAndGuard(@TempDir Path dir) throws Exception {
        System.setProperty("harness.data.dir", dir.toString());
        try {
            var bs = new ChatBlockStore(dir.resolve("sessions"));
            String longDetail = "x".repeat(5000);
            String ref = bs.save("sess_a", "get_quote", longDetail);
            assertNotNull(ref, "长结果应存 sidecar");
            assertEquals(longDetail, bs.load("sess_a", ref));

            // 短结果不存
            assertNull(bs.save("sess_a", "get_quote", "short"));

            // 路径逃逸防护
            assertNull(bs.load("sess_a", "../../../etc/passwd"));
            assertNull(bs.load("sess_a", "notauuid.txt"));

            // 单条 sidecar 清理（消息截断/编辑重发）
            String ref2 = bs.save("sess_a", "get_quote", "y".repeat(5000));
            assertNotNull(ref2);
            ChatAgent.cleanupSidecars(bs, "sess_a", ChatMessage.assistantOf(List.of(
                new MessageBlock.ToolResult("c2", "get_quote", "summary", ref2))));
            assertNull(bs.load("sess_a", ref2), "淘汰/截断消息应删除对应 sidecar");

            // 旧 sidecar 对账：保留当前消息引用，删除孤儿
            String keepRef = bs.save("sess_a", "get_quote", "k".repeat(5000));
            String orphanRef = bs.save("sess_a", "get_quote", "o".repeat(5000));
            assertNotNull(keepRef);
            assertNotNull(orphanRef);
            var keepMessage = ChatMessage.assistantOf(List.of(
                new MessageBlock.ToolResult("c3", "get_quote", "summary", keepRef)));
            assertEquals(2, bs.reconcile("sess_a", List.of(keepMessage)),
                "初始 ref 与本轮 orphanRef 都未被当前消息引用");
            assertEquals("k".repeat(5000), bs.load("sess_a", keepRef));
            assertNull(bs.load("sess_a", orphanRef));

            // 空快照不得被当成“没有引用”而删光目录；临时文件可回收；非 txt 不动。
            String tmp = bs.save("sess_a", "get_quote", "z".repeat(5000));
            assertNotNull(tmp);
            var blocksDir = dir.resolve("sessions").resolve("blocks").resolve("sess_a");
            Files.writeString(blocksDir.resolve("notes.md"), "keep");
            Files.writeString(blocksDir.resolve("crashed.txt.tmp"), "tmp");
            assertEquals(0, bs.reconcile("sess_a", List.of()), "空快照不删 sidecar");
            assertNotNull(bs.load("sess_a", keepRef));
            assertTrue(Files.exists(blocksDir.resolve("notes.md")));
            assertTrue(bs.reconcile("sess_a", List.of(keepMessage)) >= 1);
            assertFalse(Files.exists(blocksDir.resolve("crashed.txt.tmp")));

            // 会话清理
            bs.deleteSession("sess_a");
            assertNull(bs.load("sess_a", ref));
        } finally {
            System.clearProperty("harness.data.dir");
        }
    }
}
