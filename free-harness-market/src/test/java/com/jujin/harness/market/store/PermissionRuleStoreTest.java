package com.jujin.harness.market.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import com.jujin.harness.agent.tool.PermissionEngine;

import static org.junit.jupiter.api.Assertions.*;

/** permissions.json：工具级规则兼容 + 参数级 DENY/ASK（只收紧）。 */
class PermissionRuleStoreTest {

    @TempDir
    Path dir;

    private PermissionRuleStore store(Path file, String json) throws Exception {
        Files.writeString(file, json);
        var store = new PermissionRuleStore(file);
        store.reload();
        return store;
    }

    @Test
    void toolLevelRuleStillWorks() throws Exception {
        var file = dir.resolve("permissions.json");
        var store = store(file, """
            {"rules":[{"name":"ask-web","tool":"web_fetch","behavior":"ASK",
              "priority":60,"reason":"联网需确认"}]}
            """);
        try {
            var d = store.engine().evaluate("web_fetch", Map.of("url", "https://x"), null);
            assertEquals(PermissionEngine.Decision.ASK, d.decision());
            assertEquals("ask-web", d.ruleName());
        } finally {
            store.close();
        }
    }

    @Test
    void argumentGlobDenyOnlyMatchesFieldValue() throws Exception {
        var file = dir.resolve("permissions.json");
        var store = store(file, """
            {"rules":[{"name":"deny-evil","tool":"web_fetch","behavior":"DENY",
              "priority":80,"field":"url","pattern":"https://*.evil.example/*",
              "reason":"恶意域名"}]}
            """);
        try {
            var bad = store.engine().evaluate("web_fetch",
                Map.of("url", "https://a.evil.example/x"), null);
            assertEquals(PermissionEngine.Decision.DENY, bad.decision());
            assertEquals("deny-evil", bad.ruleName());

            assertEquals(PermissionEngine.Decision.ALLOW, store.engine()
                .evaluate("web_fetch", Map.of("url", "https://good.example/x"), null)
                .decision());
            assertEquals(PermissionEngine.Decision.ALLOW, store.engine()
                .evaluate("web_fetch", Map.of("other", "https://a.evil.example/x"), null)
                .decision(), "字段缺失不命中参数规则");
        } finally {
            store.close();
        }
    }

    @Test
    void argumentAskMatchesScalarAndWritesCategory() throws Exception {
        var file = dir.resolve("permissions.json");
        var store = store(file, """
            {"rules":[{"name":"ask-backfill-all","tool":"backfill_data","behavior":"ASK",
              "priority":70,"field":"all","pattern":"true","reason":"全市场回填需确认"}]}
            """);
        try {
            var cat = new StringBuilder();
            var d = store.engine().evaluate("backfill_data", Map.of("all", "true"), cat);
            assertEquals(PermissionEngine.Decision.ASK, d.decision());
            assertTrue(cat.toString().contains("all=true"), cat.toString());
        } finally {
            store.close();
        }
    }

    @Test
    void argumentAllowIsRejectedToAvoidWidening() throws Exception {
        var file = dir.resolve("permissions.json");
        var store = store(file, """
            {"rules":[
              {"name":"bad-arg-allow","tool":"web_fetch","behavior":"ALLOW",
               "priority":90,"field":"url","pattern":"https://good.example/*"},
              {"name":"deny-tool","tool":"web_fetch","behavior":"DENY",
               "priority":50,"reason":"工具级拒绝"}
            ]}
            """);
        try {
            var d = store.engine().evaluate("web_fetch",
                Map.of("url", "https://good.example/x"), null);
            assertEquals(PermissionEngine.Decision.DENY, d.decision(),
                "参数级 ALLOW 必须被跳过，不能放大权限");
            assertEquals("deny-tool", d.ruleName());
        } finally {
            store.close();
        }
    }

    @Test
    void fieldWithoutPatternOrInvalidFieldIsSkipped() throws Exception {
        var file = dir.resolve("permissions.json");
        var store = store(file, """
            {"rules":[
              {"name":"only-field","tool":"web_fetch","behavior":"DENY","field":"url"},
              {"name":"bad-field","tool":"web_fetch","behavior":"DENY",
               "field":"a.b","pattern":"x"},
              {"name":"too-priority","tool":"web_fetch","behavior":"DENY","priority":100}
            ]}
            """);
        try {
            assertEquals(0, store.reload(), "非法/内置段规则不应加载");
        } finally {
            store.close();
        }
    }
}
