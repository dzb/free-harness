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
    void multiStockComparisonStaysInChat() {
        var c = classifier.classify("分析600519和000858的经营现金流差异，只列差异");
        assertEquals(IntentClassifier.Intent.CHAT, c.intent(),
            "多标的比较不能收敛成首只股票的单票诊断");
        assertEquals(java.util.List.of("600519", "000858"), c.entities().get("codes"));
    }

    @Test
    void batchAnalysisGoesToAgentLoopNotRecommendation() {
        // 真机回归（2026-11-20）：含"建议"的批量请求被推荐意图截胡 → 无画像时直接拒绝，
        // batch_analyze 从未被调用。
        for (String msg : new String[]{
            "把自选股批量分析一下",
            "把自选股批量分析一下，给点建议",
            "批量诊断一下我的自选",
            "全部自选都跑一遍",
            "自选股都分析一下"}) {
            var c = classifier.classify(msg);
            assertEquals(IntentClassifier.Intent.CHAT, c.intent(), msg);
            assertNotEquals(IntentClassifier.Intent.STOCK_RECOMMENDATION, c.intent(), msg);
        }
    }

    @Test
    void watchlistRequestsGoToAgentLoop() {
        // 真机回归（2026-11-20）：「自选股」含"选股"，被推荐意图截胡 → 画像引导，
        // list_watchlist/watchlist_add/watchlist_remove 全部用不上。
        for (String msg : new String[]{
            "帮我把自选股列出来",
            "我的自选有哪些",
            "把 601318 加进自选",
            "从自选里删掉 600519"}) {
            assertEquals(IntentClassifier.Intent.CHAT, classifier.classify(msg).intent(), msg);
        }
    }

    @Test
    void adviceWithJianyiDoesNotHijackRecommendationPath() {
        // 真机回归（2026-12-09）：画像问答的回答里含“建议”，被荐股路径截胡；
        // 该路径发现没有结构化画像就回“您还没有设置投资画像”，用户被迫重设画像。
        for (String msg : new String[]{
            "1 可以占到1/3仓位 2 还可以投入30万资金 3 周期可以是半年-2年 "
                + "4 对宁德这种公司我不会止损，所以到达现在的价位后我才需要你的建议，看是否可以继续补",
            "宁德时代我是在347建仓100股，目前被套，你是否建议继续补仓呢？"}) {
            assertEquals(IntentClassifier.Intent.CHAT, classifier.classify(msg).intent(), msg);
        }
    }

    @Test
    void recommendationRequestsStayOnRecommendationPath() {
        // 旧推荐路径保留：单只推荐/选股仍走画像流程
        assertEquals(IntentClassifier.Intent.STOCK_RECOMMENDATION,
            classifier.classify("推荐几只股票").intent());
        assertEquals(IntentClassifier.Intent.STOCK_RECOMMENDATION,
            classifier.classify("有什么推荐").intent());
        assertEquals(IntentClassifier.Intent.STOCK_RECOMMENDATION,
            classifier.classify("帮我选股").intent());
    }

    @Test
    void ordinaryQuestionsAreUnaffected() {
        assertEquals(IntentClassifier.Intent.CHAT, classifier.classify("你好，介绍一下你自己").intent());
        assertEquals(IntentClassifier.Intent.CHAT, classifier.classify("600036 现在什么价格").intent());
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
        // （data_status/ensure_data + submit_backtest），不劫持进诊断流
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
