package com.jujin.harness.agent.tool;

import com.jujin.harness.agent.ability.AbilityRegistry.ToolFace;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.approval.ApprovalScope;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;


/** ToolRuntime 单测 — 权限裁决（DENY/ASK/ALLOW）、未知名、守卫 HARD 终止、abort 闸。 */
class ToolRuntimeTest {

    private static ToolDef tool(String name, boolean readOnly) {
        var b = ToolDef.builder(name).description("d");
        if (readOnly) b.readOnly();
        return b.executor(args -> "ran:" + name).build();
    }

    /** 缺省 owner：只读工具放行、写工具待审批（Ability 缺省语义）。 */
    private static final Ability DEFAULT_OWNER = new Ability() {
        @Override public String id() { return "test"; }
        @Override public String title() { return "T"; }
        @Override public String whenToUse() { return "W"; }
        @Override public java.util.List<ToolDef> tools(Bindings run) { return List.of(); }
    };

    private static ToolDef heavyTool(String name, boolean readOnly) {
        var b = ToolDef.builder(name).description("heavy").heavy();
        if (readOnly) b.readOnly();
        return b.executor(args -> "ran:" + name).build();
    }

    private static ToolDef tradeTool(String name) {
        return ToolDef.builder(name).description("trade").trade()
            .executor(args -> "ran:" + name).build();
    }

    private static ToolFace face(ToolDef... tools) {
        var owners = new java.util.LinkedHashMap<String, Ability>();
        for (ToolDef t : tools) owners.put(t.name(), DEFAULT_OWNER);
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(tools), List.of(DEFAULT_OWNER), Map.copyOf(owners));
    }

    /** 无 owner 的面（防御路径：一切待审批）。 */
    private static ToolFace ownerlessFace(ToolDef... tools) {
        return new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(tools), List.of(), Map.of());
    }

    @Test
    void allowExecutesAndReturnsResult() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        assertEquals("ran:t1", rt.dispatch(face(tool("t1", true)), "t1",
            JsonUtils.parseObject("{}")));
    }

    @Test
    void denyBlocksExecution() {
        var engine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("no-t1", "t1", PermissionEngine.Decision.DENY, 10, "禁用")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine);
        String out = rt.dispatch(face(tool("t1", true)), "t1", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("拒绝"), out);
        assertTrue(out.contains("禁用"), out);
    }

    @Test
    void askIsNotSilentlyExecuted() {
        var engine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("ask-t1", "t1", PermissionEngine.Decision.ASK, 10, "需审批")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine);
        String out = rt.dispatch(face(tool("t1", true)), "t1", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("待人工审批"), out);
        // 关键：ASK 不得执行（返回里没有执行结果）
        assertFalse(out.contains("ran:"), out);
    }

    @Test
    void readOnlyToolAutoAllowsButWriteToolAsks() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        // 缺省 Ability 语义：readOnly → ALLOW；写工具 → ASK（cindy fail-closed）
        assertEquals("ran:read1", rt.dispatch(face(tool("read1", true)), "read1",
            JsonUtils.parseObject("{}")));
        String out = rt.dispatch(face(tool("write1", false)), "write1",
            JsonUtils.parseObject("{}"));
        assertTrue(out.contains("待人工审批"), out);
        assertFalse(out.contains("ran:"), out);
    }

    @Test
    void ownerOverrideCanAllowWrites() {
        Ability allowAll = new Ability() {
            @Override public String id() { return "mcp"; }
            @Override public String title() { return "M"; }
            @Override public String whenToUse() { return "W"; }
            @Override public java.util.List<ToolDef> tools(Bindings run) { return List.of(); }
            @Override public boolean autoAllow(String toolName, boolean readOnly) { return true; }
        };
        var owners = Map.<String, Ability>of("w2", allowAll);
        var f = new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(tool("w2", false)), List.of(allowAll), owners);
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        assertEquals("ran:w2", rt.dispatch(f, "w2", JsonUtils.parseObject("{}")));
    }

    @Test
    void ownerlessFaceAlwaysAsks() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(ownerlessFace(tool("orphan", true)), "orphan",
            JsonUtils.parseObject("{}"));
        assertTrue(out.contains("待人工审批"), out);
    }

    // ── characterization（D2a-2 前置基线）──────────────────

    @Test
    void autoModeAllowsWritesForKnownOwner() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(tool("wt", false)), "wt", JsonUtils.parseObject("{}"),
            false, null, new ApprovalScope(ApprovalMode.AUTO));
        assertEquals("ran:wt", out);
    }

    @Test
    void readonlyModeDeniesWrites() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(tool("wt", false)), "wt", JsonUtils.parseObject("{}"),
            false, null, new ApprovalScope(ApprovalMode.READONLY));
        assertTrue(out.contains("只读模式"), out);
        assertFalse(out.contains("ran:wt"), out);
    }

    @Test
    void rememberedApprovalAllowsWrite() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var args = JsonUtils.parseObject("{}");
        var scope = new ApprovalScope(ApprovalMode.ASK);
        scope.remember("wt", args.toMap());
        assertEquals("ran:wt", rt.dispatch(face(tool("wt", false)), "wt", args,
            false, null, scope));
    }

    @Test
    void explicitUserAllowAllowsWrite() {
        var engine = new PermissionEngine(List.of(
            PermissionEngine.Rule.of("allow-wt", "wt", PermissionEngine.Decision.ALLOW, 10, "放行")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine);
        assertEquals("ran:wt", rt.dispatch(face(tool("wt", false)), "wt", JsonUtils.parseObject("{}")));
    }

    // ── heavy / trade（D2a-2）────────────────────────────

    @Test
    void heavyReadOnlyAsksEvenInAuto() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String ask = rt.dispatch(face(heavyTool("hv", true)), "hv", JsonUtils.parseObject("{}"));
        assertTrue(ask.contains("待人工审批"), ask);
        String auto = rt.dispatch(face(heavyTool("hv2", true)), "hv2",
            JsonUtils.parseObject("{}"), false, null,
            new ApprovalScope(ApprovalMode.AUTO));
        assertTrue(auto.contains("待人工审批"), auto);
        assertFalse(auto.contains("ran:"), auto);
    }

    @Test
    void heavyIgnoresOwnerAutoAllowButExplicitUserAllowWins() {
        Ability allowAll = new Ability() {
            @Override public String id() { return "mcp"; }
            @Override public String title() { return "M"; }
            @Override public String whenToUse() { return "W"; }
            @Override public java.util.List<ToolDef> tools(Bindings run) { return List.of(); }
            @Override public boolean autoAllow(String toolName, boolean readOnly) { return true; }
        };
        var heavy = heavyTool("heavy_owned", true);
        var f = new ToolFace(AgentSpec.of("ag", "Agent", List.of()),
            List.of(heavy), List.of(allowAll), Map.of("heavy_owned", allowAll));
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(f, "heavy_owned", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("待人工审批"), "owner autoAllow 不得放行 heavy: " + out);

        var engine = new PermissionEngine(List.of(PermissionEngine.Rule.of("allow-heavy",
            "heavy_owned", PermissionEngine.Decision.ALLOW, 10, "显式放行")),
            PermissionEngine.Decision.ALLOW);
        assertEquals("ran:heavy_owned", new ToolRuntime(engine)
            .dispatch(f, "heavy_owned", JsonUtils.parseObject("{}")));
    }

    @Test
    void tradeCannotBeBypassedByAutoExplicitAllowOrMemory() {
        var engine = new PermissionEngine(List.of(PermissionEngine.Rule.of("allow-trade",
            "buy", PermissionEngine.Decision.ALLOW, 10, "显式放行")),
            PermissionEngine.Decision.ALLOW);
        var rt = new ToolRuntime(engine);
        var args = JsonUtils.parseObject("{}");
        var scope = new ApprovalScope(ApprovalMode.AUTO);
        scope.remember("buy", args.toMap());

        String out = rt.dispatch(face(tradeTool("buy")), "buy", args, false, null, scope);
        assertTrue(out.contains("待人工审批"), out);
        assertFalse(out.contains("ran:buy"), out);
    }

    @Test
    void readonlyDeniesTradeBeforeAsk() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(tradeTool("sell")), "sell", JsonUtils.parseObject("{}"),
            false, null, new ApprovalScope(ApprovalMode.READONLY));
        assertTrue(out.contains("只读模式"), out);
    }

    @Test
    void timeoutReturnsErrorText() {
        var slow = ToolDef.builder("slow").description("d")
            .readOnly()
            .timeoutMs(200)
            .executor(args -> { try { Thread.sleep(5_000); } catch (InterruptedException ignored) {} return "late"; })
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        long t0 = System.currentTimeMillis();
        String out = rt.dispatch(face(slow), "slow", JsonUtils.parseObject("{}"));
        long elapsed = System.currentTimeMillis() - t0;
        assertTrue(out.contains("超时"), out);
        assertTrue(elapsed < 3_000, "应在预算内返回，实际 " + elapsed + "ms");
    }

    @Test
    void threadLocalGuardsAreIsolated() throws Exception {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        // 线程 A 跑满 30 次触发 HARD
        Thread.ofVirtual().start(() -> {
            try { for (int i = 0; i < 30; i++) rt.dispatch(face(t), "t1", args); }
            catch (ToolRuntime.AbortedException ignored) { }
        }).join();
        // 线程 B（主测试线程）不受影响
        assertEquals("ran:t1", rt.dispatch(face(t), "t1", args));
    }

    @Test
    void suspendOnAskThrowsPendingApproval() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("write1", false);   // 缺省 owner：写工具待审批
        var ex = assertThrows(ToolRuntime.PendingApprovalException.class,
            () -> rt.dispatch(face(t), "write1", JsonUtils.parseObject("{}"), true));
        assertEquals("write1", ex.toolName);
        assertTrue(ex.reason.contains("test"));
    }

    @Test
    void suspendOffKeepsTextSemantics() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(tool("write1", false)), "write1",
            JsonUtils.parseObject("{}"), false);
        assertTrue(out.contains("待人工审批"), "不可挂起调用方维持文本语义");
    }

    @Test
    void preDecisionAllowBypassesApproval() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("write1", false);   // 缺省下写工具待审批
        String out = rt.dispatch(face(t), "write1", JsonUtils.parseObject("{}"),
            false, PermissionEngine.Decision.ALLOW);
        assertEquals("ran:write1", out, "HITL 批准的预决策压过 owner 审批");
    }

    @Test
    void preDecisionDenyBlocksEvenReadOnly() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(tool("read1", true)), "read1",
            JsonUtils.parseObject("{}"), false, PermissionEngine.Decision.DENY);
        assertTrue(out.contains("拒绝"), out);
    }

    @Test
    void unknownToolReadableError() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        assertEquals("Unknown tool: nope",
            rt.dispatch(face(tool("t1", true)), "nope", JsonUtils.parseObject("{}")));
    }

    @Test
    void toolFailureBecomesErrorTextNotThrow() {
        var bad = ToolDef.builder("bad").description("d")
            .readOnly()
            .executor(args -> { throw new RuntimeException("boom"); }).build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        assertEquals("Error: boom", rt.dispatch(face(bad), "bad", JsonUtils.parseObject("{}")));
    }

    @Test
    void suspectedLoopInjectsWarningButExecutes() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        // 连续 4 次一字不差 → 第 1 层 SUSPECTED（不中断，警告注入结果）
        String out = null;
        for (int i = 0; i < 4; i++) out = rt.dispatch(face(t), "t1", args);
        assertNotNull(out);
        assertTrue(out.contains("[循环守卫]"), out);
        assertTrue(out.contains("ran:t1"), "SUSPECTED 不得吞掉执行结果");
    }

    @Test
    void guardHardStopAbortsAndLatches() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        // 连续 30 次（FINAL_CONSECUTIVE_LIMIT）→ HARD → AbortedException
        for (int i = 0; i < 29; i++) {
            rt.dispatch(face(t), "t1", args);
        }
        assertThrows(ToolRuntime.AbortedException.class,
            () -> rt.dispatch(face(t), "t1", args));
        // abort 闸：后续调用不再执行、不再抛，直接返回终止文本
        String after = rt.dispatch(face(t), "t1", args);
        assertTrue(after.contains("守卫终止"), after);
    }

    @Test
    void newRunScopeClearsTheLatch() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var t = tool("t1", true);
        var args = JsonUtils.parseObject("{\"q\":\"x\"}");
        for (int i = 0; i < 30 && !rtBlocked(rt); i++) {
            try { rt.dispatch(face(t), "t1", args); } catch (ToolRuntime.AbortedException ignored) { }
        }
        assertTrue(rt.dispatch(face(t), "t1", args).contains("守卫终止"));
        try (var scope = rt.beginRun()) {
            // 新 scope 可再次执行（不被上一 run 的 abort 闸污染）
            assertEquals("ran:t1", rt.dispatch(face(t), "t1", args));
        }
    }

    private static boolean rtBlocked(ToolRuntime rt) {
        try {
            return rt.dispatch(face(tool("t1", true)), "t1",
                JsonUtils.parseObject("{\"q\":\"x\"}")).contains("守卫终止");
        } catch (ToolRuntime.AbortedException e) { return true; }
    }

    // ── dispatchWithVerdict：复核层入口（批次 A）─────────────

    @Test
    void dispatchWithVerdictExposesSuspectedWithoutLegacyDecoration() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("t1", true));
        ToolRuntime.DispatchResult r = null;
        for (int i = 0; i < 5; i++) r = rt.dispatchWithVerdict(f, "t1", JsonUtils.parseObject("{}"));
        // 5 次一字不差 → 守卫第 1 层 SUSPECTED；原始结果不带 legacy ⚠️ 装饰
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, r.verdict().kind());
        assertFalse(r.output().contains("循环守卫"), "原始结果不应含 legacy 警告");
        assertTrue(r.output().startsWith("ran:t1"));
    }

    @Test
    void legacyDispatchKeepsSuspectedDecoration() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("t1", true));
        String out = null;
        for (int i = 0; i < 5; i++) out = rt.dispatch(f, "t1", JsonUtils.parseObject("{}"));
        assertTrue(out.contains("⚠️ [循环守卫]"), "legacy dispatch 行为保持：SUSPECTED 注入警告");
    }

    @Test
    void newRunScopeClearsGuardAndAbortedFlag() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("t1", true));
        for (int i = 0; i < 5; i++) rt.dispatchWithVerdict(f, "t1", JsonUtils.parseObject("{}"));
        try (var scope = rt.beginRun()) {
            var r = rt.dispatchWithVerdict(f, "t1", JsonUtils.parseObject("{}"));
            assertEquals(ToolLoopGuard.Kind.OK, r.verdict().kind(), "new scope 后同一调用重新计数");
        }
    }

    @Test
    void abandonedWorkerCircuitBreaksWithinScopeAndNewScopeRecovers() {
        // 弃置 worker 上限现在是 run-scope 所有权：同一 run 超限熔断，新 run 重新计数。
        var slow = ToolDef.builder("slow").description("d")
            .readOnly().timeoutMs(50)
            .executor(args -> { try { Thread.sleep(2_000); } catch (InterruptedException ignored) {} return "late"; })
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        try (var first = rt.beginRun()) {
            String last = "";
            boolean tripped = false;
            for (int i = 0; i < 40 && !tripped; i++) {
                var d = ToolDef.builder("slow_" + i).description("d")
                    .readOnly().timeoutMs(50)
                    .executor(args -> { try { Thread.sleep(2_000); } catch (InterruptedException ignored) {} return "late"; })
                    .build();
                last = rt.dispatch(face(d), "slow_" + i, JsonUtils.parseObject("{}"));
                if (last.contains("上限")) tripped = true;
            }
            assertTrue(tripped, "同一 run 弃置数达上限应熔断，最后输出: " + last);
        }
        try (var second = rt.beginRun()) {
            String after = rt.dispatch(face(slow), "slow", JsonUtils.parseObject("{}"));
            assertTrue(after.contains("超时") && !after.contains("上限"), after);
        }
    }

    @Test
    void closingOneRunScopeOnlyInterruptsItsOwnAbandonedWorker() throws Exception {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var workerA = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var workerB = new java.util.concurrent.atomic.AtomicReference<Thread>();
        var startedA = new java.util.concurrent.CountDownLatch(1);
        var startedB = new java.util.concurrent.CountDownLatch(1);
        var slowA = blockingTool("slow_a", workerA, startedA);
        var slowB = blockingTool("slow_b", workerB, startedB);
        var bReady = new java.util.concurrent.CountDownLatch(1);
        var bMayClose = new java.util.concurrent.CountDownLatch(1);
        var bDone = new java.util.concurrent.CountDownLatch(1);
        try (var host = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var scopeA = rt.beginRun();
            try {
                String out = rt.dispatch(face(slowA), "slow_a", JsonUtils.parseObject("{}"));
                assertTrue(out.contains("超时"), out);
                assertTrue(startedA.await(2, java.util.concurrent.TimeUnit.SECONDS));
                host.submit(() -> {
                    try (var scopeB = rt.beginRun()) {
                        rt.dispatch(face(slowB), "slow_b", JsonUtils.parseObject("{}"));
                        bReady.countDown();
                        try { bMayClose.await(); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    } finally {
                        bDone.countDown();
                    }
                });
                assertTrue(bReady.await(2, java.util.concurrent.TimeUnit.SECONDS));
                scopeA.close();
                waitUntil(() -> !workerA.get().isAlive());
                assertTrue(workerB.get().isAlive(),
                    "closing A's scope must not interrupt B's abandoned worker");
                bMayClose.countDown();
                assertTrue(bDone.await(2, java.util.concurrent.TimeUnit.SECONDS));
                waitUntil(() -> !workerB.get().isAlive());
            } finally {
                scopeA.close();
                bMayClose.countDown();
            }
        }
    }

    private static ToolDef blockingTool(String name,
            java.util.concurrent.atomic.AtomicReference<Thread> worker,
            java.util.concurrent.CountDownLatch started) {
        return ToolDef.builder(name).description("d").readOnly().timeoutMs(50).executor(args -> {
            worker.set(Thread.currentThread());
            started.countDown();
            try { Thread.sleep(60_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return "late";
        }).build();
    }

    private static void waitUntil(java.util.function.BooleanSupplier cond) {
        long end = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < end && !cond.getAsBoolean()) {
            try { Thread.sleep(10); } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); return;
            }
        }
    }

    // ── 工具边界：错误类别 / 只读重试 / canonical 指纹 / 排除 ──

    @Test
    void readOnlyToolRetriesOnceOnRetryableError() {
        var calls = new AtomicInteger();
        var flaky = ToolDef.builder("flaky").description("d").readOnly()
            .executor(args -> calls.incrementAndGet() == 1
                ? ToolReply.error("connection reset", ToolErrorKind.NETWORK)
                : ToolReply.ok("recovered"))
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var r = rt.dispatchWithVerdict(face(flaky), "flaky", JsonUtils.parseObject("{}"));
        assertEquals("recovered", r.output());
        assertEquals(2, calls.get(), "只读 + 可重试错误应重试一次");
        assertEquals(ToolLoopGuard.Kind.OK, r.verdict().kind());
    }

    @Test
    void writeToolNeverRetries() {
        var calls = new AtomicInteger();
        var badWrite = ToolDef.builder("bad_write").description("d")
            .executor(args -> {
                calls.incrementAndGet();
                return ToolReply.error("network down", ToolErrorKind.NETWORK);
            })
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(badWrite), "bad_write", JsonUtils.parseObject("{}"),
            false, PermissionEngine.Decision.ALLOW);
        assertTrue(out.contains("network down"), out);
        assertEquals(1, calls.get(), "写工具永不自动重试");
    }

    @Test
    void invalidArgumentDoesNotRetry() {
        var calls = new AtomicInteger();
        var badArg = ToolDef.builder("bad_arg").description("d").readOnly()
            .executor(args -> {
                calls.incrementAndGet();
                return ToolReply.error("参数缺失", ToolErrorKind.MISSING_ARGUMENT);
            })
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        String out = rt.dispatch(face(badArg), "bad_arg", JsonUtils.parseObject("{}"));
        assertEquals("参数缺失", out);
        assertEquals(1, calls.get(), "参数错误重试无意义");
    }

    @Test
    void contractErrorsActivateLoopGuardFourthLayer() {
        var badArg = ToolDef.builder("bad_arg").description("d").readOnly()
            .executor(args -> ToolReply.error("参数缺失", ToolErrorKind.MISSING_ARGUMENT))
            .build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        ToolRuntime.DispatchResult r = null;
        for (int i = 0; i < ToolLoopGuard.CONTRACT_CONSECUTIVE_LIMIT; i++) {
            r = rt.dispatchWithVerdict(face(badArg), "bad_arg",
                JsonUtils.parseObject("{\"i\":" + i + "}"));
        }
        assertNotNull(r);
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, r.verdict().kind(),
            "同工具同类参数错误连续 3 次应触发第 4 层: " + r.verdict());
    }

    @Test
    void canonicalArgsMakeKeyOrderIrrelevant() {
        var t = tool("t1", true);
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(t);
        ToolRuntime.DispatchResult r = null;
        for (int i = 0; i < 4; i++) {
            r = rt.dispatchWithVerdict(f, "t1", JsonUtils.parseObject(
                i % 2 == 0 ? "{\"a\":1,\"b\":2}" : "{\"b\":2,\"a\":1}"));
        }
        assertNotNull(r);
        assertEquals(ToolLoopGuard.Kind.SUSPECTED, r.verdict().kind(),
            "键序不同但 canonical 相同的调用应被识别为重复: " + r.verdict());
    }

    @Test
    void pollingToolIsExcludedFromLoopGuard() {
        var poll = ToolDef.builder("get_job_status").description("polling").readOnly()
            .executor(args -> "running").build();
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(poll);
        ToolRuntime.DispatchResult r = null;
        for (int i = 0; i < 8; i++) {
            r = rt.dispatchWithVerdict(f, "get_job_status", JsonUtils.parseObject("{}"));
        }
        assertNotNull(r);
        assertEquals(ToolLoopGuard.Kind.OK, r.verdict().kind(),
            "合法长轮询不应触发死循环守卫: " + r.verdict());
    }

    @Test
    void unknownToolCarriesInvalidArgumentKind() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var r = rt.dispatchWithVerdict(face(tool("t1", true)), "nope",
            JsonUtils.parseObject("{}"));
        assertFalse(r.reply().ok());
        assertEquals(ToolErrorKind.INVALID_ARGUMENT, r.reply().errorKind());
    }

    // ── 审批预检（approval v2：模式 / 记忆 / 硬闸）────────────

    @Test
    void preflightSeparatesReadOnlyFromWrite() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("read1", true), tool("write1", false));
        assertEquals(PermissionEngine.Decision.ALLOW,
            rt.preflight(f, "read1", JsonUtils.parseObject("{}"), ApprovalScope.ask()).decision());
        assertEquals(PermissionEngine.Decision.ASK,
            rt.preflight(f, "write1", JsonUtils.parseObject("{}"), ApprovalScope.ask()).decision());
    }

    @Test
    void rememberedApprovalMatchesExactArgsOnly() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("write1", false));
        var scope = ApprovalScope.ask();
        var args = JsonUtils.parseObject("{\"k\":\"v\"}");

        assertEquals(PermissionEngine.Decision.ASK,
            rt.preflight(f, "write1", args, scope).decision());
        scope.remember("write1", args.toMap());
        assertEquals(PermissionEngine.Decision.ALLOW,
            rt.preflight(f, "write1", JsonUtils.parseObject("{\"k\":\"v\"}"), scope).decision(),
            "相同参数的第二次调用免审");
        assertEquals(PermissionEngine.Decision.ASK,
            rt.preflight(f, "write1", JsonUtils.parseObject("{\"k\":\"other\"}"), scope).decision(),
            "不同参数不得被工具级记忆放行");
    }

    @Test
    void autoModeAllowsWritesButNeverBypassesAlwaysAsk() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var danger = ToolDef.builder("danger").description("d").alwaysAsk()
            .executor(args -> "ran:danger").build();
        var f = face(tool("write1", false), danger);
        var scope = new ApprovalScope(ApprovalMode.AUTO);
        assertEquals(PermissionEngine.Decision.ALLOW,
            rt.preflight(f, "write1", JsonUtils.parseObject("{}"), scope).decision());
        assertEquals(PermissionEngine.Decision.ASK,
            rt.preflight(f, "danger", JsonUtils.parseObject("{}"), scope).decision(),
            "alwaysAsk 硬闸不得被 AUTO 模式绕过");
    }

    @Test
    void readonlyModeDeniesWritesEvenWhenOwnerWouldAllow() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var f = face(tool("read1", true), tool("write1", false));
        var scope = new ApprovalScope(ApprovalMode.READONLY);
        assertEquals(PermissionEngine.Decision.ALLOW,
            rt.preflight(f, "read1", JsonUtils.parseObject("{}"), scope).decision());
        assertEquals(PermissionEngine.Decision.DENY,
            rt.preflight(f, "write1", JsonUtils.parseObject("{}"), scope).decision());
    }

    @Test
    void explicitUserAllowRuleCanOpenAWriteGate() {
        var rules = List.of(PermissionEngine.Rule.of("allow-write", "write1",
            PermissionEngine.Decision.ALLOW, 10, "用户显式允许"));
        var rt = new ToolRuntime(new PermissionEngine(rules, PermissionEngine.Decision.ALLOW));
        var pf = rt.preflight(face(tool("write1", false)), "write1",
            JsonUtils.parseObject("{}"), ApprovalScope.ask());
        assertEquals(PermissionEngine.Decision.ALLOW, pf.decision());
        assertEquals("allow-write", pf.ruleName());
    }

    @Test
    void autoModeDoesNotOpenOwnerlessWrites() {
        var rt = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var pf = rt.preflight(ownerlessFace(tool("orphan", false)), "orphan",
            JsonUtils.parseObject("{}"), new ApprovalScope(ApprovalMode.AUTO));
        assertEquals(PermissionEngine.Decision.ASK, pf.decision(),
            "owner 未知时 AUTO 也必须 fail-closed");
    }
}
