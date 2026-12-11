package com.jujin.harness.app.chat.program;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 通知模型：默认、截断、控制字符、JSON 容错、合并语义。 */
class ProgramNoticeTest {

    static ProgramNotice notice(String title, String summary) {
        return new ProgramNotice("n1", "s1", ProgramSource.LOOP, "t1",
            ProgramNotice.Status.SUCCESS, title, summary, 100L, 0L);
    }

    @Test
    void defaultUnreadAndWire() {
        var n = notice("完成", "摘要");
        assertTrue(n.unread());
        assertEquals("loop", n.source().wire());
        assertEquals("t1", n.taskId());
        assertEquals("loop:t1", n.mergeKey());
    }

    @Test
    void truncatesTitleAndSummary() {
        var n = notice("t".repeat(500), "s".repeat(5000));
        assertEquals(ProgramNotice.MAX_TITLE, n.title().length());
        assertEquals(ProgramNotice.MAX_SUMMARY, n.summary().length());
    }

    @Test
    void stripsControlCharactersKeepsNewlines() {
        var n = notice("a\u0000b\u001fc", "行1\n行2\t值\u0007");
        assertEquals("abc", n.title());
        assertEquals("行1\n行2\t值", n.summary());
    }

    @Test
    void jsonRoundTripAndBadRecordsDropped() {
        var n = notice("完成", "摘要");
        var parsed = ProgramNotice.fromJson(
            JsonUtils.parseObject(JsonUtils.toJson(n.toMap())));
        assertEquals(n, parsed);

        assertNull(ProgramNotice.fromJson(JsonUtils.parseObject(
            "{\"id\":\"n1\",\"source\":\"magic\",\"status\":\"success\"}")));
        assertNull(ProgramNotice.fromJson(JsonUtils.parseObject(
            "{\"id\":\"n1\",\"source\":\"loop\",\"status\":\"unknown\"}")));
        assertNull(ProgramNotice.fromJson(JsonUtils.parseObject(
            "{\"source\":\"loop\",\"status\":\"success\"}")));
        assertNull(ProgramNotice.fromJson(null));
    }

    @Test
    void sameContentDetectsStatusAndTextChanges() {
        var a = notice("完成", "摘要");
        var b = notice("完成", "摘要");
        assertTrue(a.sameContent(b));
        assertFalse(a.sameContent(notice("完成", "新摘要")));
        assertFalse(a.sameContent(new ProgramNotice("n1", "s1", ProgramSource.LOOP, "t1",
            ProgramNotice.Status.FAILED, "完成", "摘要", 100L, 0L)));
        assertFalse(a.sameContent(null));
    }
}
