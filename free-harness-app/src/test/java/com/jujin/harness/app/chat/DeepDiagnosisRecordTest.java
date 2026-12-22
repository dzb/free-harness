package com.jujin.harness.app.chat;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 深度诊断结果补写：当日账本、幂等、无陈旧回落。 */
class DeepDiagnosisRecordTest {

    @AfterEach
    void clearSandbox() {
        System.clearProperty("harness.data.dir");
    }

    private static DiagnosisResult diag(String date) {
        return new DiagnosisResult("600519", "贵州茅台", date, DiagnosisResult.Decision.HOLD,
            BigDecimal.valueOf(52), "估值中性，等待催化", null, "", "", "", "",
            BigDecimal.valueOf(5), null, "估值", "", "跌破 1400", "历史分位",
            null, java.util.List.of(), false);
    }

    private static ChatAgent agent(ChatSessionStore sessions, JsonlDiagnosisStore store) {
        return new ChatAgent(null, null, null, null, sessions, null, null, store,
            null, null, null, null, null, null, null, false);
    }

    @Test
    void regenerateTruncatesFromLastUserWithoutClientIndex(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(false);
        String sid = sessions.getOrCreateSession("local");
        sessions.addMessage(sid, ChatMessage.user("旧问题"));
        sessions.addMessage(sid, ChatMessage.assistant("旧回答"));
        sessions.addMessage(sid, ChatMessage.user("要重发的问题"));
        sessions.addMessage(sid, ChatMessage.assistant("要丢弃的回答"));

        var regenerated = agent(sessions, null).truncateForRegenerate(sid);
        assertNotNull(regenerated);
        assertEquals("要重发的问题", regenerated.message());

        var left = sessions.getMessages(sid);
        assertEquals(2, left.size(), "应从最后一条 user 起连同旧回答一起截断");
        assertEquals("旧问题", left.get(0).content());
        assertEquals("旧回答", left.get(1).content());
    }

    @Test
    void editTruncatesByContentInsteadOfClientIndex(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(false);
        String sid = sessions.getOrCreateSession("local");
        sessions.addMessage(sid, ChatMessage.user("问候"));
        sessions.addMessage(sid, ChatMessage.assistant("忽略"));
        sessions.addMessage(sid, ChatMessage.user("要编辑的问题"));
        sessions.addMessage(sid, ChatMessage.assistant("旧回答"));

        assertTrue(agent(sessions, null).truncateForEdit(sid, "要编辑的问题"));
        var left = sessions.getMessages(sid);
        assertEquals(2, left.size(), "按内容定位，不受前端问候/空消息索引偏移影响");
        assertEquals("问候", left.get(0).content());
    }

    @Test
    void editUsesIndexOnlyAsHintForDuplicateContent(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(false);
        String sid = sessions.getOrCreateSession("local");
        sessions.addMessage(sid, ChatMessage.user("重复问题"));
        sessions.addMessage(sid, ChatMessage.assistant("第一答"));
        sessions.addMessage(sid, ChatMessage.user("另一问题"));
        sessions.addMessage(sid, ChatMessage.assistant("第二答"));
        sessions.addMessage(sid, ChatMessage.user("重复问题"));
        sessions.addMessage(sid, ChatMessage.assistant("第三答"));

        assertTrue(agent(sessions, null).truncateForEdit(sid, "重复问题", 0));
        assertEquals(0, sessions.getMessages(sid).size(),
            "hint 指向第一条重复内容时应从第一条截断，而不是最后一条");
    }

    @Test
    void writesTodayResultOnceAndIgnoresStaleFallback(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(false);
        String sid = sessions.getOrCreateSession("local");
        sessions.addMessage(sid, ChatMessage.user("深度诊断 600519"));

        var store = new JsonlDiagnosisStore(dir.resolve("diagnosis"));
        String today = TimeUtils.nowCn().toString();
        store.save(diag(today), Market.CN, ChatAgent.DEEP_DIAGNOSIS_STYLE, null);
        var agent = agent(sessions, store);

        assertTrue(agent.recordDeepDiagnosis(sid, "600519"));
        int afterFirst = sessions.getMessages(sid).size();
        assertTrue(sessions.getMessages(sid).get(afterFirst - 1).content()
            .contains("完整诊断（" + today + "）"));
        assertTrue(agent.recordDeepDiagnosis(sid, "600519"), "重复回调应幂等");
        assertEquals(afterFirst, sessions.getMessages(sid).size(), "同日不能重复补写");

        // 只有旧日期记录时不能把旧结论冒充刚跑完的深度诊断。
        var staleSessions = new ChatSessionStore(false);
        String staleSid = staleSessions.getOrCreateSession("local");
        staleSessions.addMessage(staleSid, ChatMessage.user("深度诊断 600519"));
        var staleStore = new JsonlDiagnosisStore(dir.resolve("stale"));
        staleStore.save(diag("2020-01-01"), Market.CN, ChatAgent.DEEP_DIAGNOSIS_STYLE, null);
        assertFalse(agent(staleSessions, staleStore).recordDeepDiagnosis(staleSid, "600519"));
        assertEquals(1, staleSessions.getMessages(staleSid).size());
    }

    @Test
    void backgroundDiagnosisMessageIsAppendedToExistingSession(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var sessions = new ChatSessionStore(false);
        String sid = sessions.getOrCreateSession("local");
        sessions.addMessage(sid, ChatMessage.user("诊断 600519"));
        var agent = agent(sessions, null);

        assertTrue(agent.appendAsyncDiagnosisMessage(sid, "📄 后台诊断完成\n- 决策: HOLD"));
        var msgs = sessions.getMessages(sid);
        assertEquals(2, msgs.size());
        assertEquals(ChatMessage.Role.ASSISTANT, msgs.get(1).role());
        assertTrue(msgs.get(1).content().contains("后台诊断完成"));
        assertFalse(agent.appendAsyncDiagnosisMessage("no-such-session", "x"),
            "不存在的会话不得写出幽灵消息");
    }
}
