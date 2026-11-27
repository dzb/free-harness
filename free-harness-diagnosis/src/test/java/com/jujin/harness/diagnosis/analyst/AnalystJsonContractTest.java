package com.jujin.harness.diagnosis.analyst;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 分析师 JSON 输出契约 — emit（persona prompt 文本）⇔ consume（DiagnosisKeys.ANALYST_CORE_KEYS）
 * 双向钉住，且键不得重复。
 *
 * <p>2026-11-17：双层化加 llm_digest 时 8 处复制粘贴出重复 "llm_summary" 键
 * （JSON last-wins 无行为差异但属契约噪声）；CONSUMED_KEYS 手写副本漏
 * llm_digest。单源后本测试保证不再回退。
 */
class AnalystJsonContractTest {

    /** "Output as JSON:" 之后的平衡花括号段（模板固定单块）。 */
    private static String jsonBlock(String prompt) {
        int start = prompt.indexOf("Output as JSON:");
        if (start < 0) return null;
        int brace = prompt.indexOf('{', start);
        if (brace < 0) return null;
        int depth = 0;
        for (int i = brace; i < prompt.length(); i++) {
            char c = prompt.charAt(i);
            if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return prompt.substring(brace, i + 1);
            }
        }
        return null;
    }

    private static final Pattern KEY_IN_BLOCK = Pattern.compile("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:");

    private static List<String> keysIn(String block) {
        var m = KEY_IN_BLOCK.matcher(block);
        var seen = new ArrayList<String>();
        while (m.find()) seen.add(m.group(1));
        return seen;
    }

    private record Persona(String cls, String roleValue, List<String> domainKeys) { }

    /** 7 角色 + 各自域专属键（键名改动必须过这里——消费方/序列化都在仓内）。 */
    private static final List<Persona> PERSONAS = List.of(
        new Persona("AnalystTechnical", "analyst_technical",
            List.of("keyLevels", "trendStage", "volumeConfirmation")),
        // Fundamentals 渲染走 value 分支（CURRENT 为 null）；momentum/garp 分支
        // 域键不同（upcomingEvent/trendImpact… 与 industryOutlook/peg/moatWidth…），
        // 由 sourceFilesHaveNoDuplicateSummaryLines 复查重复
        new Persona("AnalystFundamentals", "analyst_fundamentals",
            List.of("intrinsicValueEstimate", "currentPrice", "marginOfSafety", "valueType",
                "catalyst", "catalystTimeline", "conviction", "financialHealth", "moatWidth")),
        new Persona("AnalystSentiment", "analyst_sentiment",
            List.of("keyTopics", "newsCount", "contrarianSignal",
                "sentimentSubstance", "sentimentStage")),
        new Persona("AnalystNews", "analyst_news",
            List.of("keyEvents", "mostImpactfulEvent", "pricedIn", "catalystPotential")),
        new Persona("AnalystPolicy", "analyst_policy",
            List.of("policyEvents", "transmissionChain", "industryDirection",
                "overallRating", "timeWindow")),
        new Persona("AnalystLockup", "analyst_lockup",
            List.of("insiderActivity", "lockupEvents", "reductionPressure", "threeMonthRisk")),
        new Persona("AnalystHotMoney", "analyst_hot_money",
            List.of("mainForceSignal", "northboundSignal", "hotConcept",
                "sectorRotation", "speculationIntensity", "capitalPhase")));

    @Test
    void everyPersonaEmitsCoreKeysExactlyOncePlusDomainKeys() throws Exception {
        for (var p : PERSONAS) {
            Class<?> c = Class.forName("com.jujin.harness.diagnosis.analyst." + p.cls());
            // 构造签名各异（Fundamentals 多 FundamentalsStore、Sentiment 多 SearchRouter…）——
            // 取参数最多的构造器全 null 实例化：domainPrompt 是纯文本，不触碰依赖
            var ctor = c.getDeclaredConstructors()[0];
            for (var k : c.getDeclaredConstructors())
                if (k.getParameterCount() > ctor.getParameterCount()) ctor = k;
            ctor.setAccessible(true);
            Object analyst = ctor.newInstance(
                java.util.Arrays.stream(ctor.getParameterTypes())
                    .map(t -> null).toArray());
            String prompt = invokeDomainPrompt(analyst);
            String block = jsonBlock(prompt);
            assertNotNull(block, p.cls() + " 缺 Output as JSON 块");

            List<String> keys = keysIn(block);
            var uniq = new LinkedHashSet<>(keys);
            assertEquals(keys.size(), uniq.size(),
                p.cls() + " JSON 键重复: " + diff(keys, uniq)
                    + " —— 重复键是复制粘贴事故，JSON last-wins 掩盖行为差异");

            for (String core : DiagnosisKeys.ANALYST_CORE_KEYS)
                assertTrue(uniq.contains(core), p.cls() + " 缺核心键 " + core);

            List<String> llmKeys = uniq.stream().filter(k -> k.startsWith("llm_")).toList();
            assertEquals(new LinkedHashSet<>(DiagnosisKeys.ANALYST_CORE_KEYS), new LinkedHashSet<>(llmKeys),
                p.cls() + " llm_* 键超出核心契约——要么进 ANALYST_CORE_KEYS，要么改名");

            for (String dk : p.domainKeys())
                assertTrue(uniq.contains(dk), p.cls() + " 缺域键 " + dk);

            assertTrue(block.contains("\"" + p.roleValue() + "\""),
                p.cls() + " role 值不符");
        }
    }

    /** source 级复查：momentum/garp 等其余风格分支同样不得有重复键（渲染只覆盖缺省分支）。 */
    @Test
    void sourceFilesHaveNoDuplicateSummaryLines() throws Exception {
        // 模块根从类路径推导（target/test-classes → 上两级）：不依赖 surefire/jeno 的
        // user.dir——Maven 的 target/test-work 曾让本测试静默跳过。
        var loc = java.nio.file.Path.of(AnalystJsonContractTest.class.getProtectionDomain()
            .getCodeSource().getLocation().toURI());
        var src = loc.getParent().getParent().resolve(
            "src/main/java/com/jujin/harness/diagnosis/analyst");
        assertTrue(java.nio.file.Files.isDirectory(src), "源码目录不存在: " + src);
        try (var files = java.nio.file.Files.list(src)) {
            for (var f : files
                    .filter(x -> x.getFileName().toString().startsWith("Analyst")).toList()) {
                String text = java.nio.file.Files.readString(f);
                // 只在一个文本块（一个风格分支）内查重——跨分支同名键是不同渲染路径，合法。
                boolean inBlock = false;
                var seen = new LinkedHashSet<String>();
                var dups = new LinkedHashSet<String>();
                for (var line : text.lines().toList()) {
                    String t = line.strip();
                    if (t.contains("\"\"\"")) { inBlock = !inBlock; seen.clear(); continue; }
                    if (!inBlock || !t.startsWith("\"llm_")) continue;
                    String key = t.substring(0, t.indexOf("\":") + 1);
                    if (!seen.add(key)) dups.add(key);
                }
                assertTrue(dups.isEmpty(), f.getFileName() + " 文本块内重复键: " + dups);
            }
        }
    }

    private static String diff(List<String> a, LinkedHashSet<String> b) {
        var counts = new LinkedHashSet<String>();
        for (String k : a) if (java.util.Collections.frequency(a, k) > 1) counts.add(k);
        return String.join(", ", counts);
    }

    /** domainPrompt 是 protected 实例方法——同包反射直调；CURRENT 为 null → 走缺省风格分支。 */
    private static String invokeDomainPrompt(Object analyst) throws Exception {
        var m = AnalystBase.class.getDeclaredMethod("domainPrompt", Market.class);
        m.setAccessible(true);
        return (String) m.invoke(analyst, Market.CN);
    }
}
