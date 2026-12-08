package com.jujin.harness.agent.approval;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 审批动作/决策/会话记忆的纯逻辑。 */
class ApprovalDecisionTest {

    @Test
    void actionParsesLegacyAndNewWireValues() {
        assertEquals(ApprovalAction.APPROVE, ApprovalAction.parse("allow"));
        assertEquals(ApprovalAction.APPROVE, ApprovalAction.parse("APPROVE"));
        assertEquals(ApprovalAction.APPROVE, ApprovalAction.parse("y"));
        assertEquals(ApprovalAction.REJECT, ApprovalAction.parse("deny"));
        assertEquals(ApprovalAction.REJECT, ApprovalAction.parse("n"));
        assertEquals(ApprovalAction.SKIP, ApprovalAction.parse("skip"));
        assertNull(ApprovalAction.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ApprovalAction.parse("maybe"),
            "脏值必须报错，不能静默当作拒绝");
    }

    @Test
    void modifiedArgsAreDefensivelyCopied() {
        var args = new java.util.LinkedHashMap<String, Object>();
        args.put("amount", 800);
        var d = ApprovalDecision.approve().modifiedArgs(args);
        args.put("amount", 999);
        assertEquals(800, d.modifiedArgs().get("amount"));
        assertThrows(UnsupportedOperationException.class,
            () -> d.modifiedArgs().put("x", 1));
    }

    @Test
    void scopeRemembersExactToolAndArgs() {
        var scope = ApprovalScope.ask();
        assertFalse(scope.isRemembered("w1", Map.of("k", "v")));
        assertTrue(scope.remember("w1", Map.of("k", "v")));
        assertTrue(scope.isRemembered("w1", Map.of("k", "v")));
        assertFalse(scope.isRemembered("w1", Map.of("k", "other")));
        assertFalse(scope.isRemembered("w2", Map.of("k", "v")));
        assertFalse(scope.remember("w1", Map.of("k", "v")), "重复记住返回 false");
    }

    @Test
    void scopeFingerprintIsOrderIndependent() {
        var a = new java.util.LinkedHashMap<String, Object>();
        a.put("x", 1);
        a.put("y", List.of(1, 2));
        var b = new java.util.LinkedHashMap<String, Object>();
        b.put("y", List.of(1, 2));
        b.put("x", 1);
        assertEquals(ApprovalScope.fingerprint("t", a), ApprovalScope.fingerprint("t", b));
        assertNotEquals(ApprovalScope.fingerprint("t", a), ApprovalScope.fingerprint("u", a));
    }

    @Test
    void scopeEvictsOldestBeyondLimit() {
        var scope = new ApprovalScope(ApprovalMode.ASK, 2);
        scope.remember("t", Map.of("i", 1));
        scope.remember("t", Map.of("i", 2));
        scope.remember("t", Map.of("i", 3));
        assertEquals(2, scope.rememberedCount());
        assertFalse(scope.isRemembered("t", Map.of("i", 1)), "最早的一条被淘汰");
        assertTrue(scope.isRemembered("t", Map.of("i", 3)));
    }

    @Test
    void modeParsesWireAliases() {
        assertEquals(ApprovalMode.ASK, ApprovalMode.parse("default"));
        assertEquals(ApprovalMode.AUTO, ApprovalMode.parse("autoApprove"));
        assertEquals(ApprovalMode.READONLY, ApprovalMode.parse("plan"));
        assertEquals(ApprovalMode.ASK, ApprovalMode.parse(null));
        assertEquals("readonly", ApprovalMode.READONLY.wire());
        assertThrows(IllegalArgumentException.class, () -> ApprovalMode.parse("bypass"));
    }

    @Test
    void fingerprintHandlesJsonObjectAndArrayWithoutRecursing() {
        var json = com.jujin.freeway.commons.json.JsonUtils.parseObject(
            "{\"b\":[1,{\"y\":2,\"x\":1}],\"a\":\"v\"}");
        var map = new java.util.LinkedHashMap<String, Object>();
        map.put("a", "v");
        map.put("b", List.of(1, Map.of("x", 1, "y", 2)));
        // 键顺序不同、JsonObject vs Map —— 规范 JSON 相同，指纹必须相同
        assertEquals(ApprovalScope.fingerprint("t", map),
            ApprovalScope.fingerprint("t", json.toMap()));
        assertNotNull(ApprovalScope.fingerprint("t", Map.of("j", json)));
    }
}
