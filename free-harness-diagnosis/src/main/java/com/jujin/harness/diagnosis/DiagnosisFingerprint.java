package com.jujin.harness.diagnosis;

import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.diagnosis.prompt.DiagnosisPrompts;
import com.jujin.harness.diagnosis.prompt.MarketLabels;
import com.jujin.harness.diagnosis.prompt.RoleSpec;
import com.jujin.harness.diagnosis.prompt.StyleDirectives;
import com.jujin.harness.diagnosis.analyst.AnalystBase;
import com.jujin.harness.diagnosis.analyst.AnalystFundamentals;
import com.jujin.harness.diagnosis.analyst.AnalystHotMoney;
import com.jujin.harness.diagnosis.analyst.AnalystLockup;
import com.jujin.harness.diagnosis.analyst.AnalystNews;
import com.jujin.harness.diagnosis.analyst.AnalystPolicy;
import com.jujin.harness.diagnosis.analyst.AnalystSentiment;
import com.jujin.harness.diagnosis.analyst.AnalystTechnical;
import com.jujin.harness.diagnosis.node.AssumptionExtractor;
import com.jujin.harness.diagnosis.node.CatalystHunter;
import com.jujin.harness.market.Market;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Computes a change fingerprint for diagnosis caching.
 *
 * <p>Two components:
 * <ol>
 *   <li><b>logicHash</b> — changes when DAG, prompts, style, or config change</li>
 *   <li><b>dataFingerprint</b> — changes when new K-line, news, or announcements arrive</li>
 * </ol>
 *
 * <p>If both match a cached result from the same day, the diagnosis can be
 * served from cache without re-running the full DAG + LLM pipeline.
 */
public final class DiagnosisFingerprint {

    private final KLineStore klineStore;
    private final NewsCache newsCache;
    private final AnnouncementsCache announcementsCache;
    private final SectorCache sectorCache;
    private final LlmClient fastLlm;
    private final LlmClient deepLlm;
    private final LlmClient thinkingLlm;

    @Inject
    public DiagnosisFingerprint(KLineStore klineStore, NewsCache newsCache,
                              AnnouncementsCache announcementsCache, SectorCache sectorCache,
                              @Inject("fast") LlmClient fastLlm,
                              @Inject("deep") LlmClient deepLlm,
                              @Inject("thinking") LlmClient thinkingLlm) {
        this.klineStore = klineStore;
        this.newsCache = newsCache;
        this.announcementsCache = announcementsCache;
        this.sectorCache = sectorCache;
        this.fastLlm = fastLlm;
        this.deepLlm = deepLlm;
        this.thinkingLlm = thinkingLlm;
    }

    /**
     * Compute a combined change fingerprint for (code, market, investStyle, mode).
     * Returns empty if logic hash cannot be computed.
     *
     * <p>mode 必须入指纹（审计 2026-09）：旧实现不含 mode，当日先跑 light 后跑 full
     * 会因指纹相同而直接命中 light 结果 — 付费的 full 请求拿到浅度报告且无从分辨。
     */
    public Optional<String> fingerprint(String code, Market market, InvestStyleProfile style,
                                         String mode, String dagJson,
                                         int debateRounds, int riskRounds) {
        return fingerprint(code, market, style, mode, dagJson, debateRounds, riskRounds, "");
    }

    /**
     * 带请求上下文的指纹：附件正文、图片清单和账户必须参与，否则同日换材料/换账户
     * 会命中旧结论（审计 2026-12-05 #02）。
     */
    public Optional<String> fingerprint(String code, Market market, InvestStyleProfile style,
                                         String mode, String dagJson, int debateRounds,
                                         int riskRounds, String requestContext) {
        String logic = logicHash(style, mode, dagJson, debateRounds, riskRounds);
        if (logic == null) return Optional.empty();
        String data = dataFingerprint(code, market)
            + "|ctx:" + sha256(requestContext == null ? "" : requestContext);
        return Optional.of(sha256(logic + "|" + data));
    }

    /** Hash of diagnosis logic — changes on code/config/prompt deploy. */
    String logicHash(InvestStyleProfile style, String mode, String dagJson,
                     int debateRounds, int riskRounds) {
        if (dagJson == null) return null;
        String input = dagJson
            + "|" + style.id()
            + "|" + (mode != null ? mode : "full")
            + "|" + style.coreBelief()
            + "|" + style.decisionFrame()
            + "|" + debateRounds
            + "|" + riskRounds
            + "|" + promptHash(style)
            // 审计 2026-11-18 P1-3：换模型/网关/输出预算后指纹必须变，否则同日缓存
            // 继续吐旧模型的旧结论
            + "|" + llmIdentity();
        return sha256(input);
    }

    /** 三个 LLM 客户端的身份（网关+模型+预算+温度）——换模型/网关即换指纹。
     *  null 客户端（测试/未装配）按 "none" 占位——NPE 防御。 */
    private String llmIdentity() {
        return idOf(fastLlm) + "|" + idOf(deepLlm) + "|" + idOf(thinkingLlm);
    }

    private static String idOf(LlmClient c) {
        return c != null ? c.identity() : "none";
    }

    /**
     * Hash of the prompt text actually sent to the model for this style.
     *
     * <p>The fingerprint previously covered only the DAG JSON, so editing a prompt
     * left it unchanged and same-day requests were served a stale result produced by
     * the OLD prompt — making prompt improvements invisible until the next day.
     *
     * <p>2026-11-18 P1-3 扩面：补齐 7 分析师 domain prompt、catalyst/assumptions
     * 静态 prompt、辩论双方/中立裁判/观察员身份句（RoleSpec.openingOf）、
     * dataImmunity 与 PM loop 契约。残余：debate/risk 正文的运行期拼装部分无静态
     * 真源可哈希——改正文时同步演进 debateRounds 之外的常量（如 PipelineContract
     * 版本键），见该方法注释。
     */
    static String promptHash(InvestStyleProfile style) {
        String id = style.id();
        var all = new StringBuilder();
        all.append(StyleDirectives.analystLens(id)).append('\u0000')
           .append(StyleDirectives.argumentDiscipline()).append('\u0000')
           .append(StyleDirectives.holdPolicy(id)).append('\u0000')
           .append(StyleDirectives.evidenceDimensions(id)).append('\u0000')
           .append(StyleDirectives.dataImmunity()).append('\u0000')
           .append(DiagnosisPrompts.pm(Market.CN, id)).append('\u0000')
           .append(DiagnosisPrompts.plan(Market.CN)).append('\u0000')
           .append(DiagnosisPrompts.trader(Market.CN));
        // 7 分析师 domain prompt（纯文本方法，无实例状态——null 依赖安全；
        // 各角色构造参数不一，改构造签名时这里同步——编译失败即提醒）
        for (var a : new AnalystBase[]{
                new AnalystTechnical(null, null),
                new AnalystFundamentals(null, null, null, null),
                new AnalystSentiment(null, null, null),
                new AnalystNews(null, null, null),
                new AnalystPolicy(null, null),
                new AnalystLockup(null, null),
                new AnalystHotMoney(null, null, null)}) {
            all.append('\u0000').append(a.domainPrompt(Market.CN));
        }
        // 辅助节点静态 prompt
        all.append('\u0000').append(CatalystHunter.CATALYST_PROMPT)
           .append('\u0000').append(AssumptionExtractor.ASSUMPTION_PROMPT)
           .append('\u0000').append(AssumptionExtractor.ASSUMPTION_SHORT_PROMPT);
        // 辩论/复核身份句（正文运行期拼装，静态可达部分 = openingOf + 直译句式）
        String cn = MarketLabels.marketLabel(Market.CN);
        all.append('\u0000').append(RoleSpec.openingOf("Bull Debater", cn))
           .append('\u0000').append(RoleSpec.openingOf("Bear Debater", cn))
           .append('\u0000').append(RoleSpec.openingOf("Neutral Referee", cn))
           .append('\u0000').append(RoleSpec.openingOf("Bias Hunter", cn));
        // PM loop（quick）契约（审计 2026-11-18-R2 A9）：此前只哈希 SPEC 的 objective/
        // successCriteria——改 preamble（取证纪律/取价规则/数据免疫）或 outputSpec
        // （JSON 模板/完整性自检）后同日缓存仍命中旧结果。现在走模型自己声明的
        // 静态 prompt 指纹（promptFingerprint()），覆盖 SPEC + preamble 静态段 +
        // outputSpec + 工具面 schema，避免靠"记得改 SPEC"的人工纪律。
        all.append('\u0000').append(PmLoopDiagnosis.promptFingerprint());
        return sha256(all.toString());
    }

    /** Aggregate latest data dates for a stock. */
    String dataFingerprint(String code, Market market) {
        var sb = new StringBuilder();
        sb.append("kline:");
        klineStore.latestDate(code, market, KLineStore.Period.DAILY)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|news:");
        newsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|announce:");
        announcementsCache.latestDate(code)
            .ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        sb.append("|sector:");
        latestSectorDate().ifPresentOrElse(d -> sb.append(d), () -> sb.append("none"));
        return sb.toString();
    }

    private Optional<LocalDate> latestSectorDate() {
        Optional<LocalDate> c = sectorCache.latestDate("eastmoney", "concept");
        Optional<LocalDate> i = sectorCache.latestDate("eastmoney", "industry");
        if (c.isPresent() && i.isPresent())
            return c.get().isAfter(i.get()) ? c : i;
        return c.isPresent() ? c : i;
    }

    public static String sha256(String input) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (Exception e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
