package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.KEY;
import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.analysis.NodeOutput;
import com.jujin.agent.analysis.debate.BullBearDebate;
import com.jujin.agent.data.NewsClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;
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
        String code = ctx.getAs(KEY.CODE);
        LOG.info("Catalyst hunter starting for {}", code);

        var input = new StringBuilder();
        input.append("=== 7份分析师报告 ===\n");
        input.append(BullBearDebate.buildAnalystReportContext(ctx));
        input.append("\n=== 综合投资论点 ===\n");
        input.append(
            ctx.<String>getAs(KEY.THESIS) != null
                ? ctx.<String>getAs(KEY.THESIS)
                : "(无)"
        );

        try {
            JsonObject r = deepLlm.chatStructured(
                CATALYST_PROMPT,
                input.toString()
            );
            String summary = NodeOutput.nv(r, KEY.LLM_CATALYST_SUMMARY, "");
            NodeOutput.put(ctx, "catalyst", summary, "neutral");
            ctx.put(KEY.CATALYST_EVENTS,
                NodeOutput.nv(r, KEY.LLM_CATALYST_IDENTIFIED, "[]"));
            ctx.put(KEY.CATALYST_NEAR_TERM_WATCH,
                NodeOutput.nv(r, KEY.LLM_CATALYST_NEAR_TERM, ""));
            LOG.info("Catalyst hunter done for {}", code);
        } catch (Exception e) {
            LOG.error("Catalyst hunter failed: {}", e.getMessage(), e);
            NodeOutput.put(ctx, "catalyst", "", "neutral");
            ctx.put(KEY.ERROR_CATALYST, e.getMessage());
        }
    }

    public static String buildContext(FlowContext ctx) {
        String s = NodeOutput.output(ctx, "catalyst");
        if (s == null || s.isBlank()) return "";
        var sb = new StringBuilder("=== 催化事件分析 ===\n");
        sb.append(s).append("\n");
        String events = ctx.<String>getAs("catalyst_events");
        if (events != null && !events.isBlank()) sb.append(events).append("\n");
        String watch = ctx.<String>getAs(KEY.CATALYST_NEAR_TERM_WATCH);
        if (watch != null && !watch.isBlank()) sb.append("近期关注: ")
            .append(watch)
            .append("\n");
        return sb.toString();
    }

    private static final String CATALYST_PROMPT = """
        You are a catalyst event analyst. Review the 7 analyst reports and
        investment thesis below. Identify ALL potential catalysts — events
        that could trigger significant price moves (positive or negative).

        For each catalyst:
        1. What is the specific event?
        2. Timeline: near-term (< 1 month), medium-term (1-3 months), or long-term (> 3 months)?
        3. Probability: how likely is it to occur? (high > 60%, medium 30-60%, low < 30%)
        4. Price impact if it occurs: magnitude estimate (minimal, moderate, significant)
        5. Is the market already pricing this in, or is it under-appreciated?

        Search for news to verify the probability and timing of each catalyst.
        Look for earnings dates, product launch announcements, regulatory
        decision timelines, M&A rumors, and index rebalancing schedules.

        Output as JSON: {
          "llm_catalyst_summary": "<2-3 sentence summary of the catalyst landscape in Chinese>",
          "llm_catalyst_identified": [
            {"event":"<description>","timeline":"near|medium|long","probability":"high|medium|low","direction":"positive|negative|either","impact":"minimal|moderate|significant","pricedIn":true|false}
          ],
          "llm_catalyst_near_term": "<what to watch in the next month, in Chinese>"
        }
        """;
}
