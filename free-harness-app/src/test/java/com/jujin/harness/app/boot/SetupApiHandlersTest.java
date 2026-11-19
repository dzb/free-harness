package com.jujin.harness.app.boot;

import com.jujin.harness.diagnosis.LlmCredentials;
import com.jujin.harness.infra.web.SearchCredentials;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** /api/setup 统一状态：只回脱敏值、effective 链推导、错误分类。 */
class SetupApiHandlersTest {

    private static final String SECRET = "sk-verysecret-9876";

    @Test
    void statusNeverLeaksFullKey() {
        var llm = new LlmCredentials(SECRET, "https://api.deepseek.com/v1");
        var search = new SearchCredentials(SECRET, null, "deepseek,ddg", "true");

        String json = com.jujin.freeway.commons.json.JsonUtils.toJson(
            SetupApiHandlers.buildStatus(llm, search, null));

        assertFalse(json.contains(SECRET), "响应里不得出现完整 key: " + json);
        assertTrue(json.contains("…9876"), "必须给脱敏值");
    }

    @Test
    void effectiveChainSkipsDeepseekWithoutKey() {
        var search = new SearchCredentials("", null, "deepseek,ddg", "true");
        @SuppressWarnings("unchecked")
        var status = (Map<String, Object>) SetupApiHandlers
            .buildStatus(null, search, null).get("search");
        assertEquals(List.of("ddg"), status.get("effective"),
            "没配搜索 key → deepseek 不进生效链，只剩 DDG");
        assertEquals(false, status.get("configured"));
    }

    @Test
    void effectiveChainIncludesDeepseekWithKey() {
        var search = new SearchCredentials(SECRET, null, "deepseek,ddg", "true");
        @SuppressWarnings("unchecked")
        var status = (Map<String, Object>) SetupApiHandlers
            .buildStatus(null, search, null).get("search");
        assertEquals(List.of("deepseek", "ddg"), status.get("effective"));
        assertEquals(true, status.get("configured"));
    }

    @Test
    void webToolsEnabledExposed() {
        var off = new SearchCredentials("", null, null, "false");
        var on = new SearchCredentials("", null, null, "true");
        @SuppressWarnings("unchecked")
        var offMap = (Map<String, Object>) SetupApiHandlers.buildStatus(null, off, null).get("webTools");
        @SuppressWarnings("unchecked")
        var onMap = (Map<String, Object>) SetupApiHandlers.buildStatus(null, on, null).get("webTools");
        assertEquals(false, offMap.get("enabled"));
        assertEquals(true, onMap.get("enabled"));
    }

    @Test
    void webToolsSourceReflectsTriState() {
        var auto = new SearchCredentials("sk-abc", null, null, "");
        var explicit = new SearchCredentials("sk-abc", null, null, "false");
        @SuppressWarnings("unchecked")
        var autoMap = (Map<String, Object>) SetupApiHandlers.buildStatus(null, auto, null).get("webTools");
        @SuppressWarnings("unchecked")
        var explicitMap = (Map<String, Object>) SetupApiHandlers.buildStatus(null, explicit, null).get("webTools");
        assertEquals("auto-key", autoMap.get("source"));
        assertEquals(true, autoMap.get("enabled"), "没设过 + 有 key → 开");
        assertEquals("explicit", explicitMap.get("source"));
        assertEquals(false, explicitMap.get("enabled"), "显式 false 不被 key 覆盖");
    }

    @Test
    void llmSectionShowsConfiguredAndMasked() {
        var llm = new LlmCredentials(SECRET, "https://gw.example.com/v1");
        @SuppressWarnings("unchecked")
        var status = (Map<String, Object>) SetupApiHandlers.buildStatus(llm, null, null).get("llm");
        assertEquals(true, status.get("configured"));
        assertEquals("…9876", status.get("masked"));
        assertEquals("https://gw.example.com/v1", status.get("baseUrl"));
    }

    @Test
    void providersAlwaysListDdg() {
        var search = new SearchCredentials("", null, null, "false");
        @SuppressWarnings("unchecked")
        var status = (Map<String, Object>) SetupApiHandlers.buildStatus(null, search, null).get("search");
        @SuppressWarnings("unchecked")
        var providers = (List<Map<String, Object>>) status.get("providers");
        assertTrue(providers.stream().anyMatch(p -> "ddg".equals(p.get("name"))
            && Boolean.TRUE.equals(p.get("configured"))), "DDG 免密钥，永远可用");
        assertTrue(providers.stream().anyMatch(p -> "deepseek".equals(p.get("name"))
            && Boolean.FALSE.equals(p.get("configured"))));
    }

    @Test
    void errorClassification() {
        assertEquals("401 鉴权失败（key 无效或无权限）", SetupApiHandlers.classify(401, "x"));
        assertEquals("401 鉴权失败（key 无效或无权限）", SetupApiHandlers.classify(403, "x"));
        assertTrue(SetupApiHandlers.classify(404, "x").contains("端点不存在"));
        assertTrue(SetupApiHandlers.classify(429, "x").contains("限流"));
        assertTrue(SetupApiHandlers.classify(500, "x").startsWith("HTTP 500"));
    }

    @Test
    void parseModelIdsToleratesShapes() {
        assertEquals(List.of("deepseek-chat", "deepseek-reasoner"),
            SetupApiHandlers.parseModelIds(
                "{\"data\":[{\"id\":\"deepseek-chat\"},{\"id\":\"deepseek-reasoner\"}]}"));
        assertTrue(SetupApiHandlers.parseModelIds("{\"data\":[]}").isEmpty());
        assertTrue(SetupApiHandlers.parseModelIds("not json").isEmpty());
        assertTrue(SetupApiHandlers.parseModelIds(null).isEmpty());
    }
}
