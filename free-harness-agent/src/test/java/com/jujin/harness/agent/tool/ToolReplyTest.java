package com.jujin.harness.agent.tool;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** ToolReply 边界：旧字符串自动 legacy 包装；显式状态原样保留。 */
class ToolReplyTest {

    @Test
    void legacyStringWrapsAndTextIsUnchanged() throws Exception {
        var def = ToolDef.builder("t_legacy").description("d").readOnly()
            .executor(args -> "hello").build();
        var r = def.executeReply(null);
        assertTrue(r.legacy(), "旧工具字符串标记为 legacy");
        assertTrue(r.ok());
        assertFalse(r.degraded());
        assertEquals("hello", r.text());
        assertEquals("hello", def.execute(null));
    }

    @Test
    void explicitDegradedReplyIsPreserved() throws Exception {
        var def = ToolDef.builder("t_deg").description("d").readOnly()
            .executor(args -> ToolReply.degraded("fallback data", "主源限流，走兜底"))
            .build();
        var r = def.executeReply(null);
        assertFalse(r.legacy());
        assertTrue(r.ok(), "降级仍是成功");
        assertTrue(r.degraded());
        assertEquals("主源限流，走兜底", r.meta().get("degradedReason"));
        assertEquals("fallback data", def.execute(null));
    }

    @Test
    void errorReplyIsNotOk() throws Exception {
        var def = ToolDef.builder("t_err").description("d").readOnly()
            .executor(args -> ToolReply.error("参数缺失")).build();
        var r = def.executeReply(null);
        assertFalse(r.ok());
        assertFalse(r.legacy());
        assertEquals("参数缺失", r.text());
    }

    @Test
    void nonStringNonReplyIsJsonEncoded() throws Exception {
        var def = ToolDef.builder("t_obj").description("d").readOnly()
            .executor(args -> java.util.Map.of("a", 1)).build();
        var r = def.executeReply(null);
        assertTrue(r.legacy());
        assertTrue(r.text().contains("\"a\":1"));
    }
}
