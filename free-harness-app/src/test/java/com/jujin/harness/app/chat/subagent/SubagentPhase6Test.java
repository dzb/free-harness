package com.jujin.harness.app.chat.subagent;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.ToolDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 6 补充契约（开发者 SubagentAbilityTest/SubagentProfileTest 之外的边界）：
 * timeout/CANCELLED 空 reason 的回落、prompt strip 与 4000 边界、account 缺省、
 * 以及用真实 AbilityRegistry 解析子代理工具面（无递归、无写工具、全只读）。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class SubagentPhase6Test {

    private static ToolDef task(SubagentRunner runner, String... bindings) {
        var map = new LinkedHashMap<String, Object>();
        String sessionId = bindings.length > 0 ? bindings[0] : "s1";
        if (sessionId != null) map.put("sessionId", sessionId);
        if (bindings.length > 1 && bindings[1] != null) map.put("account", bindings[1]);
        return new SubagentAbility(runner)
            .tools(Ability.Bindings.of(Map.copyOf(map))).get(0);
    }

    @Test
    void timeoutAndBlankErrorFallBackToStatus() throws Exception {
        var timeout = task((p, s, a) -> SubagentResult.timeout("超过 3 分钟"));
        var timeoutReply = timeout.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(timeoutReply.ok());
        assertTrue(timeoutReply.text().contains("子代理未完成（timeout）"), timeoutReply.text());
        assertTrue(timeoutReply.text().contains("超过 3 分钟"));

        var blankFailure = task((p, s, a) -> SubagentResult.failure(""));
        var failureReply = blankFailure.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(failureReply.ok());
        assertTrue(failureReply.text().contains("FAILED"),
            "error 为空时回落到状态名: " + failureReply.text());

        var blankCancel = task((p, s, a) -> SubagentResult.cancelled(""));
        var cancelReply = blankCancel.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}"));
        assertFalse(cancelReply.ok());
        assertTrue(cancelReply.text().contains("CANCELLED"), cancelReply.text());
    }

    @Test
    void successTrimsPromptAndHitsBoundaries() throws Exception {
        AtomicReference<String> seen = new AtomicReference<>();
        AtomicInteger calls = new AtomicInteger();
        var tool = task((prompt, sessionId, accountId) -> {
            calls.incrementAndGet();
            seen.set(prompt);
            return SubagentResult.success("ok", 1, List.of());
        });

        var reply = tool.executeReply(JsonUtils.parseObject("{\"prompt\":\"  查估值  \"}"));
        assertTrue(reply.ok(), "成功必须是 ok ToolReply");
        assertEquals("查估值", seen.get(), "交给子代理的 prompt 必须 strip");
        assertEquals(1, calls.get());

        String boundary = "x".repeat(4000);
        var body = JsonUtils.parseObject(
            tool.execute(JsonUtils.parseObject("{\"prompt\":\"" + boundary + "\"}")));
        assertEquals("success", body.getString("status"));
        assertEquals(4000, seen.get().length(), "4000 字符边界应受理");
        assertEquals(2, calls.get());
    }

    @Test
    void missingAccountIsPassedAsNull() throws Exception {
        AtomicReference<String> seenAccount = new AtomicReference<>("unset");
        var tool = task((prompt, sessionId, accountId) -> {
            seenAccount.set(accountId);
            return SubagentResult.success("ok", 1, List.of());
        }, "s1");
        assertTrue(tool.executeReply(JsonUtils.parseObject("{\"prompt\":\"x\"}")).ok());
        assertNull(seenAccount.get(), "未绑定 account 时按 null 透传，不伪造默认值");
    }

    @Test
    void profileFaceHasNoRecursionAndNoWriteTools(@TempDir Path dir) throws Exception {
        List<String> managed = List.of("harness.data.dir", "harness.app.dir", "freeway.db.url",
            "freeway.db.username", "freeway.db.password",
            "freeway.data.warmup.skip", "freeway.data.catchup.skip",
            "freeway.scheduler.daily.skip");
        Map<String, String> previous = new LinkedHashMap<>();
        for (String key : managed) previous.put(key, System.getProperty(key));
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.scheduler.daily.skip", "true");

        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try (var c = Freeway.create(
                new com.jujin.harness.app.AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new com.jujin.harness.market.DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new com.jujin.harness.app.diagnosis.DiagnosisModule(),
                new com.jujin.harness.app.backtest.BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(),
                new com.jujin.harness.app.ops.OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(com.jujin.harness.market.store.AccountStore.class);
            var face = c.get(AbilityRegistry.class).resolve(SubagentProfile.SPEC,
                Ability.Bindings.of(Map.of("market",
                    com.jujin.harness.market.Market.CN, "account", "default",
                    "userId", "subagent-face-test")));
            var tools = face.tools();
            var names = tools.stream().map(ToolDef::name).toList();

            assertTrue(names.contains("get_quote"), "子代理面不能是空集: " + names);
            assertFalse(names.contains("task"), "子代理不得递归委派 task");
            assertFalse(names.contains("subagent"), "子代理不得含自身能力");
            for (String denied : SubagentProfile.DENIED_TOOLS) {
                assertFalse(names.contains(denied), "写工具必须被 denied 剔除: " + denied);
            }
            var writable = tools.stream().filter(t -> !t.readOnly())
                .map(ToolDef::name).toList();
            assertTrue(writable.isEmpty(),
                "子代理工具面不得残留非只读工具（READONLY 只是第二道闸）: " + writable);
        } finally {
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
            for (var entry : previous.entrySet()) {
                if (entry.getValue() == null) System.clearProperty(entry.getKey());
                else System.setProperty(entry.getKey(), entry.getValue());
            }
        }
    }
}
