package com.jujin.agent.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for conversation context and pronoun resolution.
 */
class ConversationContextTest {

    @Test
    void testContextState() {
        var ctx = new ConversationContext("test-session");

        // Set state
        ctx.setState("key1", "value1");
        ctx.setCurrentStock("600519");
        ctx.setCurrentMarket("CN");

        // Get state
        assertEquals("value1", ctx.getState("key1"));
        assertEquals("600519", ctx.getCurrentStock());
        assertEquals("CN", ctx.getCurrentMarket());
    }

    @Test
    void testMessageHistory() {
        var ctx = new ConversationContext("test-session");

        // Add messages
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.USER,
            "茅台怎么看"
        ));
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.ASSISTANT,
            "茅台基本面稳健..."
        ));

        // Get history
        var history = ctx.getHistory();
        assertEquals(2, history.size());
        assertEquals(ConversationContext.Message.Role.USER, history.get(0).role());
        assertEquals(ConversationContext.Message.Role.ASSISTANT, history.get(1).role());
    }

    @Test
    void testEntityExtraction() {
        var ctx = new ConversationContext("test-session");

        // Add message with stock code
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.USER,
            "帮我看看600519和AAPL"
        ));

        // Check extracted entities
        var mentioned = ctx.getMentionedStocks();
        assertTrue(mentioned.contains("600519"));
        assertTrue(mentioned.contains("AAPL"));

        // Current stock should be auto-set to first mention
        assertEquals("600519", ctx.getCurrentStock());
    }

    @Test
    void testPronounResolution() {
        var ctx = new ConversationContext("test-session");
        ctx.setCurrentStock("600519");

        // Resolve "它"
        String resolved = PronounResolver.resolve("它的PE是多少", ctx);
        assertTrue(resolved.contains("600519"));

        // Resolve "这只股票"
        resolved = PronounResolver.resolve("这只股票怎么样", ctx);
        assertTrue(resolved.contains("600519"));
    }

    @Test
    void testPreviousStockResolution() {
        var ctx = new ConversationContext("test-session");

        // Mention two stocks
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.USER,
            "看看600519"
        ));
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.USER,
            "再看看000858"
        ));

        // Resolve "上一个"
        String resolved = PronounResolver.resolve("上一个怎么样", ctx);
        assertTrue(resolved.contains("600519"));
    }

    @Test
    void testStockCodeExtraction() {
        var codes = PronounResolver.extractStockCodes("帮我看看600519和AAPL的行情");

        assertEquals(2, codes.size());
        assertTrue(codes.contains("600519"));
        assertTrue(codes.contains("AAPL"));
    }

    @Test
    void testContainsPronouns() {
        assertTrue(PronounResolver.containsPronouns("它的PE是多少"));
        assertTrue(PronounResolver.containsPronouns("这只股票怎么样"));
        assertTrue(PronounResolver.containsPronouns("上一个的价格"));
        assertFalse(PronounResolver.containsPronouns("600519的行情"));
    }

    @Test
    void testContextMetadata() {
        var ctx = new ConversationContext("test-session");
        ctx.setCurrentStock("600519");
        ctx.addMessage(new ConversationContext.Message(
            ConversationContext.Message.Role.USER,
            "茅台怎么看"
        ));

        var meta = ctx.getMetadata();
        assertEquals("test-session", meta.get("sessionId"));
        assertEquals(1, meta.get("messageCount"));
        assertEquals("600519", meta.get("currentStock"));
    }

    @Test
    void testContextExpiration() throws InterruptedException {
        var ctx = new ConversationContext("test-session");

        // Should not be expired immediately
        assertFalse(ctx.isExpired());

        // Note: Full expiration test would require waiting 30 minutes
        // or mocking time, so we just verify the method exists
    }
}
