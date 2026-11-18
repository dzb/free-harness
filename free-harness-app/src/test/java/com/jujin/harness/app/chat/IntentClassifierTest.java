package com.jujin.harness.app.chat;

import com.jujin.harness.market.TickerResolver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 意图分类器路由回归 — agent 时代的路由语义钉：
 * 裸代码/明确诊股动词 → 诊断流；名称命中但无诊股动词 → 对话（工具循环自主处理）；
 * 工具类请求不得被股票名误劫持（实测 "用 mcp 工具 echo TUI测试" 曾被路由进诊断流）。
 */
class IntentClassifierTest {

    private final IntentClassifier classifier = new IntentClassifier();

    @BeforeAll
    static void seedResolver() {
        TickerResolver.cache("贵州茅台", "600519");
        TickerResolver.cache("TUI", "300001");
    }

    @Test
    void bareSixDigitCodeGoesToDiagnosis() {
        var c = classifier.classify("600519");
        assertEquals(IntentClassifier.Intent.DIAGNOSIS, c.intent());
        assertEquals("600519", c.entities().get("code"));
    }

    @Test
    void explicitDiagnosisVerbGoesToDiagnosis() {
        var c = classifier.classify("诊断一下600519");
        assertEquals(IntentClassifier.Intent.DIAGNOSIS, c.intent());
        assertEquals("600519", c.entities().get("code"));
    }

    @Test
    void tickerNormalizerRejectsSixCharChinese() {
        // 回归（2026-11-07）：normalize 只查长度，"诊断一下茅台"（6 个汉字）曾被当成代码
        assertEquals("", com.jujin.harness.market.TickerNormalizer.normalize("诊断一下茅台"));
        assertEquals("600519", com.jujin.harness.market.TickerNormalizer.normalize("600519"));
    }

    @Test
    void nameHitWithoutDiagnosisVerbGoesToChat() {
        // 仅名称命中（无诊股动词/无行情问法）→ 对话，工具循环自主处理
        var c = classifier.classify("贵州茅台");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent(), "名称命中不应当作诊断");
    }

    @Test
    void toolRequestMustNotBeHijackedByStockName() {
        // 回归：TickerResolver 命中 "TUI"（真实股票简称）曾把工具请求劫持进诊断流
        var c = classifier.classify("用 mcp_fx_echo 工具 echo 一句TUI测试");
        assertNotEquals(IntentClassifier.Intent.DIAGNOSIS, c.intent(),
            "工具请求不得被股票名劫持进诊断流");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent());
    }

    @Test
    void quoteKeywordStillWinsOverDiagnosis() {
        // 行情问法是 CHAT 的前置守卫（挡在诊断流之外），由工具循环处理
        var c = classifier.classify("600519 现在多少钱");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent());
    }

    @Test
    void dataAndBacktestQuestionsGoToChat() {
        // 路由原则：数据覆盖/回测相关问法由 chat 工具循环处理
        // （resolve_data + submit_backtest），不劫持进诊断流
        var c = classifier.classify("600036 本地有什么数据？够不够做回测？");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent(),
            "数据覆盖/回测问法不得被代码劫持进诊断流");
        var c2 = classifier.classify("帮我看一下这个策略的回测结果");
        assertEquals(IntentClassifier.Intent.CHAT, c2.intent());
    }

    @Test
    void watchlistIntentWins() {
        // 自选操作归 CHAT（工具循环 watchlist_add/remove 处理），挡在诊断流之外
        var c = classifier.classify("帮我把茅台加到自选里");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent());
    }

    @Test
    void bareRiskKeywordMustNotHijack() {
        // 2026-11-14 实测回归："报告里批价和风险分别是什么"曾被裸"风险"劫持进画像引导
        var c = classifier.classify("报告里批价和风险分别是什么");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent(),
            "普通讨论中的'风险'一词不得劫持进画像引导");
        // 成词后仍进画像引导
        assertEquals(IntentClassifier.Intent.PROFILE_GUIDANCE, classifier.classify("我的风险偏好怎么样").intent());
        assertEquals(IntentClassifier.Intent.PROFILE_GUIDANCE, classifier.classify("帮我设置投资画像").intent());
        assertEquals(IntentClassifier.Intent.PROFILE_GUIDANCE, classifier.classify("投资风格调整一下").intent());
    }
}
