package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.infra.memory.MemoryStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * M2 验收（memory-design §6）：提炼落桶正确 / digested 幂等 / 失败可重试 /
 * slug 白名单 / L2 升格门槛。沙箱 = harness.data.dir。
 */
class SessionConsolidatorTest {

    private static String oldDataDir;
    private static ChatSessionStore sessions;
    private static MemoryStore memories;
    private static com.jujin.freeway.db.Database db;

    @BeforeAll
    static void setUp(@TempDir Path dir) {
        oldDataDir = System.getProperty("harness.data.dir");
        System.setProperty("harness.data.dir", dir.toString());
        sessions = new ChatSessionStore(true);
        db = com.jujin.freeway.db.Database.create(
            com.jujin.freeway.db.PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("mem.db") + "?busy_timeout=10000", "sa", ""));
        memories = new MemoryStore(db);
    }

    @AfterAll
    static void tearDown() {
        // Windows：@TempDir 删除前必须释放 SQLite 句柄
        if (db != null) db.close();
        if (oldDataDir != null) System.setProperty("harness.data.dir", oldDataDir);
        else System.clearProperty("harness.data.dir");
    }

    /** app 模块本地 fake——chatStructured 返回固定 JSON（LlmClientFake 在 diagnosis test 作用域）。 */
    private static LlmClient fakeLlm(String structuredJson) {
        var resp = JsonUtils.parseObject(structuredJson);
        return new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String sp, String um) {
                return resp;
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithTools(String sp, String um,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) {
                return resp;
            }
        };
    }

    private static SessionConsolidator consolidator(String structuredJson) {
        return new SessionConsolidator(sessions, memories, fakeLlm(structuredJson));
    }

    /** 队列式 fake——按调用序返回不同 JSON（提炼→提炼→升格 各一次 structured 调用）。 */
    private static SessionConsolidator queueConsolidator(String... jsons) {
        var queue = new java.util.ArrayDeque<com.jujin.freeway.commons.json.JsonObject>();
        for (String j : jsons) queue.add(JsonUtils.parseObject(j));
        var llm = new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String sp, String um) {
                return queue.isEmpty() ? JsonUtils.parseObject("{}") : queue.removeFirst();
            }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithTools(String sp, String um,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) {
                return queue.isEmpty() ? JsonUtils.parseObject("{}") : queue.removeFirst();
            }
        };
        return new SessionConsolidator(sessions, memories, llm);
    }

    private static String sessionId(String userId, String... turns) {
        var prev = sessions.currentSessionId(userId);
        if (prev != null) sessions.clearSession(prev);   // 测试隔离：强制新会话（新 sid 无 digested sidecar）
        String sid = sessions.getOrCreateSession(userId);
        for (String t : turns) {
            String[] kv = t.split("\\|", 2);
            sessions.addMessage(sid, new ChatMessage(
                "user".equals(kv[0]) ? ChatMessage.Role.USER : ChatMessage.Role.ASSISTANT,
                kv[1], java.time.LocalDateTime.now()));
        }
        return sid;
    }

    private static final String GOOD = """
        {"preferences":[{"slug":"capital_first","title":"资金面优先","content":"用户偏好先看资金面再看技术面"}],
         "facts":[{"slug":"holding_moutai","title":"持仓背景","content":"用户持有 600519 成本 1500"}],
         "conclusions":"本轮确认资金面优先的讨论框架，未决：量价背离的量化标准"}""";

    @Test
    void consolidationWritesRightBuckets() {
        var c = consolidator(GOOD);
        String sid = sessionId("local",
            "user|帮我看看 600519 怎么样",
            "assistant|好的，先看资金面…",
            "user|我一直习惯先看资金流",
            "assistant|理解，这轮资金面数据如下…");
        int n = c.consolidate(sid);
        assertEquals(3, n, "1 digest + 1 pref + 1 fact");

        // 落桶：user 类型 principal=default（local→default 映射），digest=harness
        assertEquals("default", memories.read("user_pref_capital_first").principal());
        assertEquals("default", memories.read("user_fact_holding_moutai").principal());
        assertEquals("harness", memories.read("sess_digest_" + sid).principal());
        assertTrue(sessions.isDigested(sid));
    }

    @Test
    void noNewMessagesMeansNoRewrite() {
        var c = consolidator(GOOD);
        String sid = sessionId("local",
            "user|再说一下量价背离",
            "assistant|背离需要量价数据…",
            "user|有没有量化标准",
            "assistant|暂无固定阈值…");
        assertEquals(3, c.consolidate(sid));
        assertEquals(0, c.consolidate(sid), "已 digested 不重复提炼");
    }

    @Test
    void watermarkContinuationAfterRestartedChat() throws Exception {
        // 审计 P1 回归：重启续聊复用 sid，水位线保证新内容仍被提炼（会话级布尔会永久丢失）
        var c = consolidator(GOOD);
        String sid = sessionId("local",
            "user|第一轮对话", "assistant|好", "user|看看 600519", "assistant|资金面数据…");
        assertEquals(3, c.consolidate(sid));
        // 用户继续在同一 sid 聊（重启续聊场景：无 clear，sid 不变）
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.USER,
            "其实我偏好先看龙虎榜", java.time.LocalDateTime.now().plusMinutes(30)));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.ASSISTANT,
            "龙虎榜数据如下", java.time.LocalDateTime.now().plusMinutes(31)));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.USER,
            "记住这个习惯", java.time.LocalDateTime.now().plusMinutes(32)));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.ASSISTANT,
            "已理解", java.time.LocalDateTime.now().plusMinutes(33)));
        // GOOD fake 再次返回偏好提取 → 水位后新内容被处理
        assertEquals(3, c.consolidate(sid), "水位后的新消息应再次提炼（而非被布尔标记拦截）");
        assertTrue(sessions.digestedWatermark(sid) != null);
    }

    @Test
    void tooFewMessagesSkippedWithoutLlm() {
        var c = consolidator(GOOD);
        String sid = sessionId("local", "user|嗨", "assistant|您好");
        assertEquals(0, c.consolidate(sid));
        assertFalse(sessions.isDigested(sid), "未提炼不标记");
    }

    @Test
    void llmFailureNotMarkedRetryLater() {
        var c = new SessionConsolidator(sessions, memories, new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String sp, String um)
                throws java.io.IOException, InterruptedException { throw new java.io.IOException("上游 500"); }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithTools(String sp, String um,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) throws java.io.IOException { throw new java.io.IOException("上游 500"); }
        });
        String sid = sessionId("local",
            "user|看看 000858", "assistant|五粮液数据…", "user|资金面如何", "assistant|…");
        assertEquals(0, c.consolidate(sid), "LLM 失败不写");
        assertFalse(sessions.isDigested(sid), "失败不标记——下次触发重试");
    }

    @Test
    void slugWhitelistRejectsInjection() {
        var c = consolidator("{\"preferences\":[{\"slug\":\"../evil/../x\",\"title\":\"t\","
            + "\"content\":\"应该被拒绝\"}],\"facts\":[],\"conclusions\":\"ok\"}");
        String sid = sessionId("local",
            "user|a", "assistant|b", "user|c", "assistant|d");
        int n = c.consolidate(sid);
        assertEquals(1, n, "只有 digest 通过（1 条）");
        assertNull(memories.read("user_pref_../evil/../x"));
        assertTrue(sessions.isDigested(sid), "有效提炼（digest）仍标记");
    }

    @Test
    void l2NeedsTwoRecentDigests() {
        // 自足：本测试内造两条近 24h digest（队列式 fake：提炼×2 + 升格×1）
        var c = queueConsolidator(GOOD, GOOD,
            "{\"patterns\":[{\"slug\":\"recurring_capital_first\","
                + "\"title\":\"跨会话模式\",\"content\":\"多轮会话都先讨论资金面\"}]}");
        c.consolidate(sessionId("alice_l2",
            "user|看看 600519", "assistant|资金面…", "user|我的习惯", "assistant|记住了"));
        // 单条 digest → 无"跨会话"可言，零 LLM 短路
        assertEquals(0, c.upgradeDigests());
        c.consolidate(sessionId("alice_l2",
            "user|再看看板块", "assistant|资金面领先…", "user|结论是啥", "assistant|资金面优先框架确认"));
        int n = c.upgradeDigests();
        assertEquals(1, n);
        var p = memories.read("upgraded_recurring_capital_first");
        assertNotNull(p);
        assertEquals("pattern", p.type());
        assertEquals("harness", p.principal());
    }

    @Test
    void writeFailureDoesNotAdvanceWatermark() throws Exception {
        // 审计 P2-5 回归：记忆写入全失败时水位不推进（否则数据永久丢失）
        // 写失败注入：正常建库后把表删掉 → 后续 write 的 INSERT 抛异常
        var failDb = com.jujin.freeway.db.Database.create(
            com.jujin.freeway.db.PoolConfig.defaults(
                "jdbc:sqlite:" + java.nio.file.Files.createTempDirectory("memfail")
                    .resolve("x.db") + "?busy_timeout=10000", "sa", ""));
        var failingStore = new MemoryStore(failDb);
        failDb.execute("DROP TABLE memories");
        failDb.execute("DROP TABLE memory_fts");
        var c = new SessionConsolidator(sessions, failingStore, fakeLlm(GOOD));
        String sid = sessionId("wfail",
            "user|a", "assistant|b", "user|c", "assistant|d");
        assertEquals(0, c.consolidate(sid));
        assertNull(sessions.digestedWatermark(sid), "写失败不推进水位（下次重试）");
    }

    @Test
    void idleSweepRespectsIdleWindowAndDigested() {
        var c = consolidator(GOOD);
        // 新会话（消息 timestamp=now）不满足 idle 720 分钟 → 0
        String fresh = sessionId("local", "user|新会话", "assistant|好", "user|好的", "assistant|嗯");
        assertEquals(0, c.consolidateIdle(720, 10));
        assertFalse(sessions.isDigested(fresh));
    }

    @Test
    void stockFactsLandInStockDomain() {
        String sid = sessions.getOrCreateSession("userS");
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.USER,
            "看下这份报告：600519 批价 2150 元，库存 4.1 周", java.time.LocalDateTime.now()));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.ASSISTANT,
            "记录了这些数据", java.time.LocalDateTime.now()));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.USER,
            "那库存数据可靠吗", java.time.LocalDateTime.now()));
        sessions.addMessage(sid, new ChatMessage(ChatMessage.Role.ASSISTANT,
            "报告口径已记录", java.time.LocalDateTime.now()));
        var c = consolidator("""
            {"preferences":[],"facts":[],"conclusions":"",
             "stockFacts":[{"slug":"600519_price","title":"600519 批价与库存",
                            "content":"批价 2150 元，渠道库存 4.1 周"}]}""");
        assertEquals(1, c.consolidate(sid), "stockFacts 应落 1 条");
        var hits = memories.searchRanked("600519", "userS", 10);
        assertTrue(hits.stream().anyMatch(h -> "stock".equals(h.rec().type())),
            "应写入 stock 域: " + hits);
    }
}
