package com.jujin.harness.diagnosis.analyst;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.market.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AnalystBase 单例并发污染回归（审计 2026-09）。
 *
 * <p>旧实现把 mySummary/currentSession 等存在单例实例字段上，7 个角色在虚拟线程
 * 上并行、多个诊断并发时 A 的结果会写进 B 的报告。新实现 per-run 状态按线程隔离。
 */
class AnalystBaseConcurrencyTest {

    /** 回声角色：summary 编码本次 code，callLlm 双线程会合放大旧实现的交叉窗口。 */
    static class EchoAnalyst extends AnalystBase {
        final CountDownLatch bothInLlm;
        EchoAnalyst(int parties) {
            super(null, null);
            bothInLlm = parties > 0 ? new CountDownLatch(parties) : null;
        }
        @Override public String role() { return "echo"; }
        @Override public String label() { return "回声"; }
        @Override protected String buildContext(FlowContext ctx, String code, String name, Market m) {
            return "CTX:" + code;
        }
        @Override protected JsonObject callLlm(String context, String name, Market m) throws Exception {
            if (bothInLlm != null) {
                bothInLlm.countDown();
                // 两线程都进入 LLM 后再继续 — 旧实现在此必然互踩实例字段
                assertTrue(bothInLlm.await(5, TimeUnit.SECONDS), "并发窗口未形成");
            }
            String code = context.substring(context.lastIndexOf(':') + 1);
            return JsonUtils.parseObject(
                "{\"llm_sentiment\":\"bullish\",\"llm_summary\":\"SUM:" + code
                + "\",\"llm_confidence\":\"75%\"}");
        }
        @Override public String domainPrompt(Market m) { return "p"; }
        @Override protected String failMessage() { return "fail"; }
    }

    /** 首次支持、其后跳过 —— 多市场移除后无 Market.US 可用，用调用序制造 skip 路径。 */
    static class SkipAfterFirstAnalyst extends EchoAnalyst {
        private final java.util.concurrent.atomic.AtomicBoolean first =
            new java.util.concurrent.atomic.AtomicBoolean(true);
        SkipAfterFirstAnalyst() { super(0); }
        @Override protected boolean supportsMarket(Market m) { return first.getAndSet(false); }
        @Override protected String skipMessage(Market m) { return "SKIP:" + m; }
    }

    private static FlowContext ctxFor(String code, Market market) {
        var ctx = FlowContext.of();
        ctx.put(DiagnosisKeys.CODE, code);
        ctx.put(DiagnosisKeys.NAME, "测试股" + code);
        ctx.put(DiagnosisKeys.MARKET, market);
        return ctx;
    }

    @Test
    void concurrentRunsDoNotCrossPollute() throws Exception {
        var analyst = new EchoAnalyst(2);
        var ctxA = ctxFor("600519", Market.CN);
        var ctxB = ctxFor("000001", Market.CN);
        var tA = Thread.ofVirtual().start(() -> analyst.analyze(ctxA));
        var tB = Thread.ofVirtual().start(() -> analyst.analyze(ctxB));
        tA.join(30_000); tB.join(30_000);

        assertEquals("SUM:600519", ctxA.<String>getAs(DiagnosisKeys.summary("echo")),
            "A 的 summary 不得被并发 run 覆写");
        assertEquals("SUM:000001", ctxB.<String>getAs(DiagnosisKeys.summary("echo")),
            "B 的 summary 不得被并发 run 覆写");
        assertEquals(75, ctxA.<Integer>getAs(DiagnosisKeys.confidence("echo")),
            "\"75%\" 宽松解析并钳制到 0-100");
        assertNull(analyst.summary(), "analyze() 结束后实例不留存任何上次结果");
        assertEquals(-1, analyst.confidence());
        assertNull(analyst.sentiment());
    }

    @Test
    void skipPathStartsFromFreshRunState() {
        var analyst = new SkipAfterFirstAnalyst();
        var run1 = ctxFor("600519", Market.CN);
        analyst.analyze(run1);
        assertEquals(75, run1.<Integer>getAs(DiagnosisKeys.confidence("echo")));

        // 旧实现：跳过路径不重置 myConfidence，上次 run 的 75 会残留成"跳过分析师的置信度"
        var run2 = ctxFor("600519", Market.CN);
        analyst.analyze(run2);
        assertEquals("SKIP:CN", run2.<String>getAs(DiagnosisKeys.summary("echo")));
        assertEquals(50, run2.<Integer>getAs(DiagnosisKeys.confidence("echo")),
            "跳过路径必须使用本次 run 的默认置信度，而非上次残留");
        assertEquals("neutral", run2.<String>getAs(DiagnosisKeys.sentiment("echo")));
    }

    @Test
    void parseConfidence_isLooseAndClamped() {
        assertEquals(75, AnalystBase.parseConfidence("75%", 50));
        assertEquals(86, AnalystBase.parseConfidence("85.5", 50));
        assertEquals(0,  AnalystBase.parseConfidence("-5", 50));
        assertEquals(100, AnalystBase.parseConfidence("200", 50));
        assertEquals(50,  AnalystBase.parseConfidence("高", 50), "无数值时沿用前值");
        assertEquals(50,  AnalystBase.parseConfidence(null, 50));
    }
}
