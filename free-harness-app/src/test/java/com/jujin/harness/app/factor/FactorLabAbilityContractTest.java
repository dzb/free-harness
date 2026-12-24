package com.jujin.harness.app.factor;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.factor.dsl.FactorDataProvider;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.dsl.FactorDslValidationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 因子实验室 4 工具契约：schema/只读/heavy/alwaysAsk/上限、create 不读行情、validate 报告、错误码。 */
class FactorLabAbilityContractTest {

    @TempDir
    Path dir;

    private static final String DATE = "2026-12-01";
    private static final String SRC = "factor my_factor { value: close; }";

    private static final class Fake implements FactorDataProvider {
        final List<String> codes = new ArrayList<>();
        final boolean touchFails;
        final List<String> dates;

        Fake(boolean touchFails) { this(touchFails, List.of(DATE)); }

        Fake(boolean touchFails, List<String> dates) {
            this.touchFails = touchFails;
            this.dates = dates;
            for (int i = 0; i < 25; i++) codes.add("c" + i);
        }

        private void guard() {
            if (touchFails) throw new AssertionError("create 不得读取行情");
        }

        @Override public List<String> tradingDates(String start, String end) {
            guard();
            return dates;
        }
        @Override public List<String> universeCodes(int limit) {
            guard();
            return codes.subList(0, Math.min(limit, codes.size()));
        }
        @Override public Double value(String code, String date, String field) {
            guard();
            if ("close".equals(field)) return (double) codes.indexOf(code);
            return null;
        }
        @Override public String category(String code, String date, String field) {
            guard();
            return null;
        }
        @Override public List<Double> series(String code, String date, String field, int n) {
            guard();
            return List.of();
        }
    }

    private FactorLabAbility ability(boolean touchFails) {
        var registry = new FactorDslRegistry(dir);
        var validation = new FactorDslValidationService(registry, new Fake(touchFails));
        return new FactorLabAbility(registry, validation);
    }

    private static ToolDef tool(FactorLabAbility a, String name) {
        return a.tools(Ability.Bindings.of(Map.of("userId", "local"))).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void exposesFourToolsWithGovernance() {
        var a = ability(false);
        var tools = a.tools(Ability.Bindings.of(Map.of("userId", "local")));
        assertEquals(4, tools.size());
        assertEquals(List.of("factor_create", "factor_validate", "factor_get", "factor_list"),
            tools.stream().map(ToolDef::name).toList());

        var create = tool(a, "factor_create");
        assertFalse(create.alwaysAsk(), "create 只存不可执行 draft；逐次审批无收益");
        assertTrue(a.autoAllow("factor_create", false), "draft 保存应自动放行");
        assertFalse(create.readOnly());
        assertEquals(10_000L, create.timeoutMs());

        var validate = tool(a, "factor_validate");
        assertTrue(validate.readOnly());
        assertEquals(ToolDef.ResourceClass.HEAVY, validate.resourceClass());
        assertTrue(a.autoAllowHeavy("factor_validate", true), "只读样本校验不应逐次审批");
        assertEquals(120_000L, validate.timeoutMs());

        assertTrue(tool(a, "factor_get").readOnly());
        assertEquals(80_000, tool(a, "factor_get").maxOutputChars());
        assertTrue(tool(a, "factor_list").readOnly());
    }

    @Test
    void createDoesNotTouchMarketData() throws Exception {
        var a = ability(true);   // 任何 provider 调用都会抛 AssertionError
        var reply = tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"my_factor\",\"name\":\"n\",\"source\":\"" + SRC.replace("\"", "\\\"")
                + "\"}"));
        assertTrue(reply.ok(), reply.text());
        var body = JsonUtils.parseObject(reply.text());
        assertTrue(body.getBoolean("ok"));
        assertEquals("custom:my_factor@1", body.getObject("factor").getString("ref"));
        assertEquals("draft", body.getObject("factor").getString("status"));
        assertTrue(body.getObject("factor").getString("sourceHash").startsWith("sha256:"));

        var dup = tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"my_factor\",\"name\":\"n\",\"source\":\"" + SRC.replace("\"", "\\\"")
                + "\"}"));
        assertFalse(dup.ok());
        assertTrue(dup.text().contains("CONFLICT"), dup.text());
    }

    @Test
    void validateReturnsCoverageReport() throws Exception {
        var a = ability(false);
        String source = SRC.replace("\"", "\\\"");
        var reply = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"source\":\"" + source + "\",\"start\":\"" + DATE
                + "\",\"end\":\"" + DATE + "\",\"horizons\":[5]}"));
        assertTrue(reply.ok(), reply.text());
        var body = JsonUtils.parseObject(reply.text());
        assertTrue(body.getBoolean("ok"));
        assertTrue(body.getBoolean("valid"));
        assertNotNull(body.getObject("summary"));
        assertTrue(body.getObject("summary").getDouble("coverage") > 0,
            body.getObject("summary").toString());
        assertNotNull(body.getObject("stats"));
        var evidence = body.getObject("evidence");
        assertNotNull(evidence, "validate must expose descriptive evidence");
        assertEquals("descriptive", evidence.getString("level"));
        assertTrue(evidence.getArray("yearStability").size() > 0);
        assertTrue(evidence.getArray("caveats").size() > 0);
        assertFalse(evidence.getBoolean("sufficientForResearch"),
            "one date + 25 codes is insufficient for research conclusions");
        assertNotNull(body.getObject("research"), "optional horizons returns research block");
        assertNotNull(body.getObject("research").getObject("byHorizon").getObject("5"));
    }

    @Test
    void validateEvidenceComputesRankPersistenceAcrossDates() {
        var registry = new FactorDslRegistry(dir);
        var validation = new FactorDslValidationService(registry,
            new Fake(false, List.of("2026-12-01", "2026-12-02")));
        var report = validation.validate("factor x { value: close; }", null, null,
            "2026-12-01", "2026-12-02", null, null, null);
        assertEquals(true, report.get("valid"));
        @SuppressWarnings("unchecked")
        var evidence = (Map<String, Object>) report.get("evidence");
        assertNotNull(evidence);
        assertEquals(1.0, ((Double) evidence.get("rankPersistence1d")), 1e-9,
            "identical cross-sectional order on both dates → rank persistence 1");
    }

    @Test
    void validateAndMarkPromotesDraftAndRecordsValidationId() {
        var registry = new FactorDslRegistry(dir);
        assertTrue(registry.createDraft("promo", "promo", "",
            "factor promo { value: close; }", List.of(), "test").ok());
        var validation = new FactorDslValidationService(registry, new Fake(false));
        var report = validation.validateAndMark("custom:promo@1", Map.of(), DATE, DATE,
            List.of(), null, null);
        assertTrue(Boolean.TRUE.equals(report.get("ok")), report.toString());
        assertNotNull(report.get("validationId"));
        assertEquals("validated", registry.get("promo", 1).status().wire());
        assertNotNull(registry.get("promo", 1).validationId());
        String validationId = String.valueOf(report.get("validationId"));
        assertEquals(registry.get("promo", 1).validationId(), validationId);
        assertTrue(java.nio.file.Files.isRegularFile(
            dir.resolve("validations").resolve(validationId + ".json")),
            "validation report must be persisted before promotion");
        var stored = registry.validationReport(validationId).orElseThrow();
        assertEquals("custom:promo@1", stored.get("factorRef"));

        var again = validation.validateAndMark("custom:promo@1", Map.of(), DATE, DATE,
            List.of(), null, null);
        assertFalse(Boolean.TRUE.equals(again.get("ok")),
            "read-only factor_validate remains separate; only a draft may be promoted");
    }

    @Test
    void validateRejectsBothOrNeitherAndUnknownFactor() throws Exception {
        var a = ability(false);
        var neither = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"start\":\"" + DATE + "\",\"end\":\"" + DATE + "\"}"));
        assertFalse(neither.ok());
        assertTrue(neither.text().contains("INVALID_ARGUMENT"), neither.text());

        var both = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"source\":\"factor x { value: close; }\",\"factorId\":\"x\","
                + "\"start\":\"" + DATE + "\",\"end\":\"" + DATE + "\"}"));
        assertFalse(both.ok());

        var missing = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"factorId\":\"custom:nope@1\",\"start\":\"" + DATE
                + "\",\"end\":\"" + DATE + "\"}"));
        assertFalse(missing.ok());
        assertTrue(missing.text().contains("因子不存在"), missing.text());
    }

    @Test
    void createParseErrorIncludesLineAndColumn() throws Exception {
        var a = ability(false);
        var reply = tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"bad_factor\",\"name\":\"n\",\"source\":"
                + "\"factor bad_factor { value: ; }\"}"));
        assertFalse(reply.ok());
        assertTrue(reply.text().contains("line") && reply.text().contains("col"),
            "解析错误必须带 line/column: " + reply.text());
    }

    @Test
    void validateRuntimeWindowOutOfRangeIsParamOutOfRange() throws Exception {
        var a = ability(false);
        String source = "factor win_factor { params: { w: int = 3 [1, 250]; } "
            + "value: ts_mean(close, $w); }";
        var reply = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"source\":\"" + source.replace("\"", "\\\"") + "\","
                + "\"params\":{\"w\":100000},"
                + "\"start\":\"" + DATE + "\",\"end\":\"" + DATE + "\"}"));
        assertFalse(reply.ok(), reply.text());
        assertTrue(reply.text().contains("PARAM_OUT_OF_RANGE"),
            "运行时越界应为 PARAM_OUT_OF_RANGE，而非静默空/UNKNOWN_PARAM: " + reply.text());
    }

    @Test
    void corruptRegistryReadPathsDoNotWriteOrGoEmpty() throws Exception {
        var a = ability(false);
        String source = SRC.replace("\"", "\\\"");
        tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"my_factor\",\"name\":\"n\",\"source\":\"" + source + "\"}"));

        var registryFile = dir.resolve("registry.json");
        String corrupt = "{broken-registry-sentinel";
        java.nio.file.Files.writeString(registryFile, corrupt);

        var get = tool(a, "factor_get").executeReply(JsonUtils.parseObject(
            "{\"factorId\":\"custom:my_factor@1\"}"));
        assertTrue(get.ok(), "get 应从 artifact 重建只读结果: " + get.text());
        assertEquals(corrupt, java.nio.file.Files.readString(registryFile), "get 后文件被改写");
        var list = tool(a, "factor_list").executeReply(JsonUtils.parseObject("{\"limit\":10}"));
        assertTrue(list.ok());
        assertEquals(1, JsonUtils.parseObject(list.text()).getInt("count"),
            "list 不得静默为空");
        assertEquals(corrupt, java.nio.file.Files.readString(registryFile), "list 后文件被改写");
        var validate = tool(a, "factor_validate").executeReply(JsonUtils.parseObject(
            "{\"factorId\":\"my_factor\",\"start\":\"" + DATE + "\",\"end\":\""
                + DATE + "\"}"));
        assertTrue(validate.ok(), "validate 应能基于 artifact 读取: " + validate.text());
        assertEquals(corrupt, java.nio.file.Files.readString(registryFile), "validate 后文件被改写");

        assertEquals(corrupt, java.nio.file.Files.readString(registryFile),
            "只读路径不得写回/修复 registry.json");
    }

    @Test
    void listHundredFactorsFitsMaxOutputCompleteJson() throws Exception {
        var registry = new FactorDslRegistry(dir);
        for (int i = 0; i < 100; i++) {
            String id = "f" + i;
            var r = registry.createDraft(id, "n" + i, "",
                "factor " + id + " { value: close; }", List.of(), "u");
            assertTrue(r.ok(), r.message());
        }
        var a = new FactorLabAbility(registry,
            new FactorDslValidationService(registry, new Fake(false)));
        var listTool = tool(a, "factor_list");
        assertEquals(80_000, listTool.maxOutputChars());

        var reply = listTool.executeReply(JsonUtils.parseObject("{\"limit\":100}"));
        assertTrue(reply.ok(), reply.text());
        assertEquals(100, JsonUtils.parseObject(reply.text()).getInt("count"));
        assertTrue(reply.text().length() < 80_000,
            "100 条摘要必须低于 maxOutputChars: " + reply.text().length());
        assertTrue(reply.text().strip().endsWith("}"));
        assertFalse(reply.text().contains("结果降级"), "不得触发截断");
    }

    @Test
    void unsupportedFieldMapsToInvalidArgument() throws Exception {
        var a = ability(false);
        var reply = tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"unsup\",\"name\":\"n\",\"source\":"
                + "\"factor unsup { value: pe_ttm; }\"}"));
        assertFalse(reply.ok());
        assertEquals(com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT,
            reply.errorKind(), reply.text());
        assertTrue(reply.text().contains("UNSUPPORTED_FIELD"), reply.text());
    }

    @Test
    void getAndListReadOnlyPaths() throws Exception {
        var a = ability(false);
        tool(a, "factor_create").executeReply(JsonUtils.parseObject(
            "{\"id\":\"my_factor\",\"name\":\"n\",\"source\":\""
                + SRC.replace("\"", "\\\"") + "\"}"));

        var get = tool(a, "factor_get").executeReply(JsonUtils.parseObject(
            "{\"factorId\":\"custom:my_factor@1\"}"));
        assertTrue(get.ok(), get.text());
        assertEquals("my_factor", JsonUtils.parseObject(get.text())
            .getObject("factor").getString("id"));

        var missing = tool(a, "factor_get").executeReply(JsonUtils.parseObject(
            "{\"factorId\":\"custom:nope@1\"}"));
        assertFalse(missing.ok());
        assertTrue(missing.text().contains("因子不存在"), missing.text());

        var list = tool(a, "factor_list").executeReply(JsonUtils.parseObject("{\"limit\":5}"));
        assertTrue(list.ok(), list.text());
        var listBody = JsonUtils.parseObject(list.text());
        assertEquals(1, listBody.getInt("count"));
        // list 只给摘要，不返回源码；JSON 必须是完整对象、无截断标记
        var item = listBody.getArray("items").getObject(0);
        assertFalse(item.containsKey("source"), "factor_list 不应返回 source: " + item);
        assertTrue(list.text().strip().endsWith("}"), "list JSON 不得被截断");
        assertFalse(list.text().contains("结果降级"), "list 不得触发输出截断");

        // 源码只经 factor_get 单独读取
        assertEquals(SRC, JsonUtils.parseObject(get.text())
            .getObject("factor").getString("source"));
    }
}
