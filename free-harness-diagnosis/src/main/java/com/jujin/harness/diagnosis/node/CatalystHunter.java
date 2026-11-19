package com.jujin.harness.diagnosis.node;
import com.jujin.harness.diagnosis.analyst.AnalystBase;
import static com.jujin.harness.diagnosis.dag.NodeOutput.thesisDigest;



import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.debate.DebateBullBear;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.model.DataRequest;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockInfo;
import com.jujin.harness.market.store.DataFetchSnapshot;
import com.jujin.harness.market.store.CachedDataReader;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Catalysts hunter — scans all analyst reports for hidden catalysts and
 * evaluates their probability and potential price impact.
 *
 * <p>Runs after the Manager synthesizes the thesis. A catalyst is any event
 * that could trigger a significant price move — earnings surprises, product
 * launches, regulatory decisions, M&A, index inclusion, etc.
 *
 * <p>Uses {@code deepLlm} because catalyst analysis involves judgment calls
 * across multiple dimensions.
 */
public final class CatalystHunter {

    private static final Logger LOG = LoggerFactory.getLogger(
        CatalystHunter.class
    );
    private final LlmClient deepLlm;
    private final NewsClient newsClient;

    @Inject
    public CatalystHunter(@Inject("deep") LlmClient deepLlm, NewsClient newsClient) {
        this.deepLlm = deepLlm;
        this.newsClient = newsClient;
    }

    public void hunt(FlowContext ctx) {
        String code = ctx.getAs(DiagnosisKeys.CODE);
        String name = ctx.getAs(DiagnosisKeys.NAME);
        LOG.info("Catalyst hunter starting for {}", code);

        var identity = ctx.<StockIdentity>getAs(DiagnosisKeys.STOCK_IDENTITY);
        var info = ctx.<StockInfo>getAs(DiagnosisKeys.STOCK_INFO);

        var input = new StringBuilder(
            identity != null ? AnalystBase.anchor(identity, info)
                             : AnalystBase.anchor(name, code));
        // Ground the LLM in current date and latest known report dates
        input.append("当前日期: ").append(com.jujin.harness.market.TimeUtils.nowCn())
            .append("。请据此判断哪些财报已发布、哪些尚未发布。\n\n");
        // Pass latest fundamentals data so LLM can see actual report dates
        var session = ctx.<DataFetchSnapshot>getAs(DiagnosisKeys.DATA_SESSION);
        var store = ctx.<CachedDataReader>getAs(DiagnosisKeys.DATA_STORE);
        List<DataItem> fundItems = List.of();
        if (session != null && store != null) {
            fundItems = AnalystBase.filterByCode(
                store.query(session, DataRequest.of(DataTopic.FINANCIALS, DataRequest.Freshness.FUNDAMENTAL)), code);
        } else {
            LOG.error("CatalystHunter: DataFetchSnapshot/DataStore unavailable"
                + " (collect node did not initialize them) — no fundamentals data");
        }
        if (!fundItems.isEmpty()) {
            input.append("=== 最新财报数据 ===\n");
            for (var item : fundItems) {
                if (item.content() != null) input.append(item.content()).append("\n");
            }
            input.append("\n");
        }
        input.append("=== 7份分析师报告 ===\n");
        input.append(DebateBullBear.buildAnalystDigest(ctx));
        input.append("\n=== 综合投资论点 ===\n");
        input.append(thesisDigest(ctx));

        try {
            JsonObject r = deepLlm.chatStructured(
                CATALYST_PROMPT,
                input.toString()
            );
            String summary = NodeOutput.nv(r, DiagnosisKeys.LLM_CATALYST_SUMMARY, "");
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_CATALYST, summary, "neutral");
            ctx.put(DiagnosisKeys.CATALYST_EVENTS,
                NodeOutput.nv(r, DiagnosisKeys.LLM_CATALYST_IDENTIFIED, "[]"));
            ctx.put(DiagnosisKeys.CATALYST_NEAR_TERM_WATCH,
                NodeOutput.nv(r, DiagnosisKeys.LLM_CATALYST_NEAR_TERM, ""));
            LOG.info("Catalyst hunter done for {}", code);
        } catch (Exception e) {
            LOG.error("Catalyst hunter failed: {}", e.getMessage(), e);
            NodeOutput.put(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_CATALYST, "", "neutral");
            ctx.put(DiagnosisKeys.ERROR_CATALYST, e.getMessage());
        }
    }

    public static String buildContext(FlowContext ctx) {
        String s = NodeOutput.output(ctx, com.jujin.harness.diagnosis.role.RoleCatalog.ID_CATALYST);
        if (s == null || s.isBlank()) return "";
        var sb = new StringBuilder("=== 催化事件分析 ===\n");
        sb.append(s).append("\n");
        String events = ctx.<String>getAs(DiagnosisKeys.CATALYST_EVENTS);
        if (events != null && !events.isBlank()) sb.append(events).append("\n");
        String watch = ctx.<String>getAs(DiagnosisKeys.CATALYST_NEAR_TERM_WATCH);
        if (watch != null && !watch.isBlank()) sb.append("近期关注: ")
            .append(watch)
            .append("\n");
        return sb.toString();
    }

    public static final String CATALYST_PROMPT = """
        Review the 7 analyst reports and
        investment thesis below. Identify ALL potential catalysts — events
        that could trigger significant price moves (positive or negative).

        IMPORTANT: The input begins with the CURRENT DATE and latest financial
        report data. Use these to avoid hallucinating dates:
        - Any report date BEFORE the current date has ALREADY been released.
        - Only events AFTER the current date are "upcoming" catalysts.
        - A股 reporting schedule: 年报 deadline April 30, 一季报 deadline April 30,
          半年报 deadline August 31, 三季报 deadline October 31.
        - If the current date is past April 30, the annual report and Q1 report
          are already out — do NOT list them as upcoming catalysts.
        - If the current date is July or later, the next earnings event is 半年报 (August).

        For each catalyst:
        1. What is the specific event?
        2. Timeline: near-term (< 1 month), medium-term (1-3 months), or long-term (> 3 months)?
        3. Probability: how likely is it to occur? (high > 60%, medium 30-60%, low < 30%)
        4. Price impact if it occurs: magnitude estimate (minimal, moderate, significant)
        5. Is the market already pricing this in, or is it under-appreciated?

        Search for news to verify the probability and timing of each catalyst.

        Output as JSON: {
          "llm_catalyst_summary": "<中文: 催化事件全景, 须写明最关键的一个事件及其时间与方向>",
          "llm_catalyst_identified": [
            {"event":"<description>","timeline":"near|medium|long","probability":"high|medium|low","direction":"positive|negative|either","impact":"minimal|moderate|significant","pricedIn":true|false}
          ],
          "llm_catalyst_near_term": "<what to watch in the next month, in Chinese>"
        }
        """ + "\n" + com.jujin.harness.diagnosis.prompt.StyleDirectives.dataImmunity();
}
