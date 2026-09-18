package com.jujin.harness.app;

import com.jujin.harness.analyst.AnalystRegistry;
import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.dag.PipelineContract;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.Graph;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/**
 * Guards the diagnosis pipeline's structural + key contract: the DAG in
 * {@code graphs/stock-diagnosis.json} must be internally consistent, must match
 * {@link PipelineContract}'s round constants, and every FlowContext key the
 * completeness gate expects for a mode must actually be written by a node
 * reachable in that mode.
 *
 * <p>Regression origin: the gate used to measure light/medium runs against a
 * full-mode key list, reporting ~35% completeness (and a bearish signal) for
 * every shallow diagnosis.
 */
class DiagnosisPipelineContractTest {

    @Test
    void graphParsesAndMatchesPipelineContractRounds() throws Exception {
        Graph graph = loadGraph();
        PipelineContract.validate(graph);

        assertTrue(graph.nodes().containsKey("start"));
        assertTrue(graph.nodes().containsKey("pm"));
        assertTrue(graph.nodes().containsKey("completeness"));

        // No medium-mode routing or nodes may linger. (mode_gate_2 exists again but
        // routes light/full around the catalyst step — it is not a medium path.)
        for (String id : nodes(graph)) {
            assertFalse(id.contains("medium"), "no medium-mode node expected: " + id);
        }
        JsonObject root = JsonUtils.parseObject(readGraphText());
        var linksArr = root.getArray("links");
        for (int i = 0; i < linksArr.size(); i++) {
            String when = linksArr.getObject(i).getString("when");
            assertTrue(when == null || !when.contains("'medium'"),
                "no medium-mode branch expected, found: " + when);
        }
    }

    @Test
    void everyLinkEndpointExists() throws Exception {
        JsonObject root = JsonUtils.parseObject(readGraphText());
        Map<String, JsonObject> nodesByName = new java.util.LinkedHashMap<>();
        var nodesArr = root.getArray("nodes");
        for (int i = 0; i < nodesArr.size(); i++)
            nodesByName.put(nodesArr.getObject(i).getString("id"), nodesArr.getObject(i));

        var linksArr = root.getArray("links");
        for (int i = 0; i < linksArr.size(); i++) {
            JsonObject link = linksArr.getObject(i);
            String from = link.getString("from");
            String to = link.getString("to");
            assertTrue(nodesByName.containsKey(from), "link 'from' unknown node: " + from);
            assertTrue(nodesByName.containsKey(to), "link 'to' unknown node: " + to);
        }
    }

    /**
     * The single most important assertion: for each mode, the keys the
     * completeness gate expects are a subset of what reachable nodes write.
     * A miss here means the gate would report a spurious shortfall.
     */
    @Test
    void prePmExpectationsAreCoveredByReachableProducersForEachMode() throws Exception {
        for (String mode : List.of(PipelineContract.MODE_LIGHT, PipelineContract.MODE_FULL)) {
            Set<String> reachable = reachableNodes(mode);
            Set<String> written = new HashSet<>();
            for (String node : reachable) written.addAll(producedBy(node));

            Set<String> expected = PipelineContract.prePmKeys(mode,
                PipelineContract.DEFAULT_DEBATE_ROUNDS);
            Set<String> missing = new TreeSet<>();
            for (String key : expected) if (!written.contains(key)) missing.add(key);

            assertTrue(missing.isEmpty(),
                "mode=" + mode + " completeness gate expects keys no reachable node writes: " + missing);
        }
    }

    @Test
    void prePmExcludesPmOutputs() {
        for (String mode : List.of(PipelineContract.MODE_LIGHT, PipelineContract.MODE_FULL)) {
            Set<String> bleed = new TreeSet<>(PipelineContract.prePmKeys(mode));
            bleed.retainAll(PipelineContract.pmKeys());
            assertTrue(bleed.isEmpty(), "PM keys must not be pre-PM expectations: " + bleed);
        }
    }

    @Test
    void lightExpectationsAreSubsetOfFull() {
        assertTrue(PipelineContract.prePmKeys(PipelineContract.MODE_FULL)
                .containsAll(PipelineContract.prePmKeys(PipelineContract.MODE_LIGHT)));
        assertTrue(PipelineContract.prePmKeys(PipelineContract.MODE_FULL).size()
            > PipelineContract.prePmKeys(PipelineContract.MODE_LIGHT).size());
    }

    @Test
    void unknownModeDefaultsToFull() {
        assertEquals(PipelineContract.MODE_FULL, PipelineContract.normalizeMode(null));
        assertEquals(PipelineContract.MODE_FULL, PipelineContract.normalizeMode(""));
        assertEquals(PipelineContract.MODE_FULL, PipelineContract.normalizeMode("medium"),
            "retired 'medium' must fall back to full, not light");
        assertEquals(PipelineContract.MODE_FULL, PipelineContract.normalizeMode("bogus"));
        assertEquals(PipelineContract.MODE_LIGHT, PipelineContract.normalizeMode(PipelineContract.MODE_LIGHT));

        var ctx = com.jujin.freeway.flow.FlowContext.of();
        assertEquals(PipelineContract.MODE_FULL, PipelineContract.modeOf(ctx));
        ctx.put(KEY.MODE, PipelineContract.MODE_LIGHT);
        assertEquals(PipelineContract.MODE_LIGHT, PipelineContract.modeOf(ctx));
    }

    /**
     * Every mode-branching gateway must route both canonical modes — otherwise a
     * run could reach a gateway and match no branch, stalling the DAG.
     */
    @Test
    void modeGatewaysRouteEveryMode() throws Exception {
        JsonObject root = JsonUtils.parseObject(readGraphText());
        Map<String, Set<String>> modesPerGateway = new java.util.LinkedHashMap<>();
        Map<String, String> defaults = new java.util.LinkedHashMap<>();
        Set<String> roundGatedGateways = new TreeSet<>();

        var linksArr = root.getArray("links");
        for (int i = 0; i < linksArr.size(); i++) {
            JsonObject link = linksArr.getObject(i);
            String from = link.getString("from");
            String when = link.getString("when");
            if (when == null) {
                defaults.merge(from, link.getString("to"),
                    (a, b) -> a + "," + b);
                continue;
            }
            if (when.contains("debate_rounds")) roundGatedGateways.add(from);
            var modes = modesPerGateway.computeIfAbsent(from, k -> new TreeSet<>());
            if (when.contains("'light'")) modes.add(PipelineContract.MODE_LIGHT);
            if (when.contains("'full'")) modes.add(PipelineContract.MODE_FULL);
            assertFalse(when.contains("'medium'"),
                "retired medium branch still present on " + from + " -> " + link.getString("to"));
        }

        for (var e : modesPerGateway.entrySet()) {
            String gateway = e.getKey();
            if (e.getValue().equals(Set.of(PipelineContract.MODE_LIGHT, PipelineContract.MODE_FULL)))
                continue;  // fully covered by conditional branches
            if (roundGatedGateways.contains(gateway))
                continue;  // covered by mutually-exclusive debate_rounds branches
            assertTrue(defaults.containsKey(gateway),
                "gateway " + gateway + " covers modes " + e.getValue()
                    + " but has no unconditional default branch");
        }
    }

    /**
     * The frontend orders/group-diagnoses SSE stages by their DAG node title.
     * Its stage table must therefore cover every <em>activity</em> node title
     * verbatim (gateway/parallel nodes are structural and emit no SSE event).
     * Fails if a graph title changes without the UI table following.
     */
    @Test
    void frontendStageTableCoversEveryGraphNodeTitle() throws Exception {
        java.nio.file.Path table = locateFrontendStageTable();
        assertNotNull(table,
            "diagnosisStages.ts not found — the UI stage ordering cannot be verified");
        String ts = java.nio.file.Files.readString(table, StandardCharsets.UTF_8);

        JsonObject root = JsonUtils.parseObject(readGraphText());
        var nodesArr = root.getArray("nodes");
        Set<String> missing = new TreeSet<>();
        for (int i = 0; i < nodesArr.size(); i++) {
            JsonObject n = nodesArr.getObject(i);
            if (!"activity".equals(n.getString("type"))) continue;
            String title = n.getString("title");
            if (title == null || title.isBlank()) continue;
            if (!ts.contains("'" + title + "'")) missing.add(title);
        }
        assertTrue(missing.isEmpty(),
            "DAG activity titles missing from frontend STAGE_ORDER (UI would sort them last): "
                + missing);
    }

    /**
     * Locate the frontend stage table by walking up from the working directory.
     * Surefire runs with user.dir = {@code target/test-work}, so module-relative
     * paths are not reliable here.
     */
    private static java.nio.file.Path locateFrontendStageTable() {
        java.nio.file.Path relative = java.nio.file.Path.of(
            "free-harness-frontend", "src", "constants", "diagnosisStages.ts");
        for (java.nio.file.Path dir = java.nio.file.Path.of("").toAbsolutePath();
             dir != null; dir = dir.getParent()) {
            java.nio.file.Path candidate = dir.resolve(relative);
            if (java.nio.file.Files.exists(candidate)) return candidate;
        }
        return null;
    }

    /**
     * Whether a link condition holds for the given mode and round count. Handles the
     * two condition shapes in the graph: mode equality and debate_rounds comparison.
     */
    private static boolean conditionSatisfied(String when, String mode, int debateRounds) {
        boolean mentionsMode = when.contains("'light'") || when.contains("'full'");
        if (mentionsMode && !when.contains("'" + mode + "'")) return false;
        if (!mentionsMode && !when.contains("debate_rounds")) return false;
        int vi = when.indexOf("debate_rounds");
        if (vi >= 0) {
            String rest = when.substring(vi + "debate_rounds".length()).strip();
            String op = rest.startsWith(">=") ? ">=" : rest.startsWith("<=") ? "<="
                      : rest.startsWith("==") ? "==" : rest.startsWith(">") ? ">"
                      : rest.startsWith("<") ? "<" : null;
            if (op != null) {
                String num = rest.substring(op.length()).strip();
                int cut = 0;
                while (cut < num.length() && Character.isDigit(num.charAt(cut))) cut++;
                if (cut > 0) {
                    int bound = Integer.parseInt(num.substring(0, cut));
                    switch (op) {
                        case ">=": if (debateRounds < bound) return false; break;
                        case "<=": if (debateRounds > bound) return false; break;
                        case "==": if (debateRounds != bound) return false; break;
                        case ">":  if (debateRounds <= bound) return false; break;
                        case "<":  if (debateRounds >= bound) return false; break;
                        default: break;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Debate rounds are configurable (default 2): the graph must define every round up
     * to the maximum, and each configured count must reach exactly that many rounds
     * before the neutral referee. Clamping must also hold for out-of-range config.
     */
    @Test
    void debateRoundsAreConfigurableAndRoutable() throws Exception {
        assertEquals(2, PipelineContract.DEFAULT_DEBATE_ROUNDS,
            "documented default is 2 rounds");

        for (int r = 1; r <= PipelineContract.DEBATE_ROUNDS_MAX; r++) {
            Set<String> reach = reachableNodes(PipelineContract.MODE_FULL, r);
            int expectedDebate = 2 * r;   // bull+bear per round
            long debateNodes = reach.stream()
                .filter(n -> n.startsWith("bull_") || n.startsWith("bear_")).count();
            assertEquals(expectedDebate, debateNodes,
                "rounds=" + r + " should route exactly " + expectedDebate + " debate nodes");
            // Every later round must be excluded, and the exit must still be reachable.
            for (int later = r; later < PipelineContract.DEBATE_ROUNDS_MAX; later++) {
                assertFalse(reach.contains("bull_" + later),
                    "rounds=" + r + " must not run bull_" + later);
            }
            assertTrue(reach.contains("neutral_debate"), "rounds=" + r + " reaches the referee");
            assertTrue(reach.contains("observer"), "rounds=" + r + " reaches the observer");
            assertTrue(reach.contains("pm"), "rounds=" + r + " reaches the PM");
        }
    }

    @Test
    void outOfRangeRoundConfigIsClamped() {
        assertEquals(1, PipelineContract.clampDebateRounds(0));
        assertEquals(1, PipelineContract.clampDebateRounds(-5));
        assertEquals(2, PipelineContract.clampDebateRounds(2));
        assertEquals(PipelineContract.DEBATE_ROUNDS_MAX,
            PipelineContract.clampDebateRounds(99));
    }

    @Test
    void completenessExpectationsFollowTheConfiguredRounds() {
        // A 2-round run must not be asked for round-3/4 keys.
        Set<String> two = PipelineContract.prePmKeys(PipelineContract.MODE_FULL, 2);
        assertTrue(two.contains(PipelineContract.prePmKeys(PipelineContract.MODE_FULL, 2)
            .stream().filter(k -> k.startsWith("bull_1")).findAny().orElse("")));
        assertTrue(two.stream().noneMatch(k -> k.startsWith("bull_2")),
            "2-round expectations must exclude round 3: " + two);
        assertTrue(two.stream().noneMatch(k -> k.startsWith("bear_2")));

        Set<String> four = PipelineContract.prePmKeys(PipelineContract.MODE_FULL, 4);
        assertTrue(four.contains(KEY.debate_argument("bull", 3)), "4 rounds include round 4");
        assertTrue(four.size() > two.size(), "more rounds => more expected keys");
    }

    // ── helpers ────────────────────────────────────────────────

    private static String readGraphText() throws Exception {
        try (var in = DiagnosisPipelineContractTest.class.getClassLoader()
                .getResourceAsStream("graphs/stock-diagnosis.json")) {
            assertNotNull(in, "graphs/stock-diagnosis.json must be on the classpath");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static Graph loadGraph() throws Exception {
        return com.jujin.freeway.flow.GraphSpec.fromText(readGraphText()).create();
    }

    private static Set<String> nodes(Graph graph) {
        return new TreeSet<>(graph.nodes().keySet());
    }

    /**
     * Nodes reachable from {@code start} for a mode at the DEFAULT debate round count.
     *
     * <p>A link condition counts as satisfiable when it references the mode, or when it
     * gates on {@code debate_rounds} with a bound the default satisfies — otherwise the
     * walk stops at the first round-gated edge and reports spuriously missing keys.
     */
    private static Set<String> reachableNodes(String mode) throws Exception {
        return reachableNodes(mode, PipelineContract.DEFAULT_DEBATE_ROUNDS);
    }

    private static Set<String> reachableNodes(String mode, int debateRounds) throws Exception {
        JsonObject root = JsonUtils.parseObject(readGraphText());
        Map<String, List<String>> adj = new java.util.LinkedHashMap<>();
        var linksArr = root.getArray("links");
        for (int i = 0; i < linksArr.size(); i++) {
            JsonObject link = linksArr.getObject(i);
            String when = link.getString("when");
            if (when != null && !conditionSatisfied(when, mode, debateRounds)) continue;
            adj.computeIfAbsent(link.getString("from"), k -> new ArrayList<>()).add(link.getString("to"));
        }
        Set<String> seen = new HashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push("start");
        seen.add("start");
        while (!stack.isEmpty()) {
            for (String next : adj.getOrDefault(stack.pop(), List.of())) {
                if (seen.add(next)) stack.push(next);
            }
        }
        return seen;
    }

    /**
     * FlowContext keys a given DAG node writes. Derived from the node producers
     * in the analyst module; unknown nodes write nothing (they must not be
     * relied upon by the gate).
     */
    private static Set<String> producedBy(String node) {
        var keys = new HashSet<String>();
        switch (node) {
            case "collect" -> keys.addAll(List.of(KEY.CODE, KEY.MARKET, KEY.NAME,
                KEY.VOLATILITY_METRICS, KEY.summary("collect"), KEY.sentiment("collect")));
            case "quality_gate" -> keys.addAll(List.of(KEY.QUALITY_SUMMARY,
                KEY.QUALITY_FAILURE_COUNT, KEY.summary("quality_gate"), KEY.sentiment("quality_gate")));
            case "manager" -> keys.addAll(List.of(KEY.THESIS,
                KEY.summary("manager"), KEY.sentiment("manager")));
            case "assumptions" -> keys.addAll(List.of(KEY.summary("assumptions"),
                KEY.sentiment("assumptions")));
            case "plan" -> keys.addAll(List.of(KEY.INVESTMENT_PLAN, KEY.LLM_PLAN_ENTRY_RANGE,
                KEY.LLM_PLAN_STOP_LOSS, KEY.LLM_PLAN_TARGET, KEY.LLM_PLAN_HORIZON,
                KEY.LLM_PLAN_RISK_REWARD, KEY.summary("plan"), KEY.sentiment("plan")));
            case "trader" -> keys.addAll(List.of(KEY.TRADER_PLAN,
                KEY.summary("trader"), KEY.sentiment("trader")));
            case "neutral_debate" -> keys.addAll(List.of(KEY.NEUTRAL_NET_TILT, KEY.NEUTRAL_STRONGER_SIDE,
                KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT, KEY.NEUTRAL_BULL_STRONGEST,
                KEY.NEUTRAL_BEAR_STRONGEST, KEY.NEUTRAL_BLIND_SPOTS, KEY.NEUTRAL_ADVICE,
                KEY.NEUTRAL_CONFIDENCE, KEY.summary("neutral_debate"), KEY.sentiment("neutral_debate")));
            case "observer" -> keys.addAll(List.of(KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
                KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES, KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE,
                KEY.summary("observer"), KEY.sentiment("observer")));
            case "catalyst" -> keys.addAll(List.of(KEY.CATALYST_EVENTS, KEY.CATALYST_NEAR_TERM_WATCH,
                KEY.summary("catalyst"), KEY.sentiment("catalyst")));
            default -> {
                for (var a : AnalystRegistry.ALL) {
                    if (a.role().equals(node)) {
                        keys.addAll(List.of(KEY.summary(node), KEY.sentiment(node), KEY.confidence(node)));
                    }
                }
                for (int r = 0; r < PipelineContract.DEBATE_ROUNDS_MAX; r++) {
                    for (String side : List.of("bull", "bear")) {
                        if (node.equals(side + "_" + r)) {
                            keys.addAll(List.of(KEY.debate_argument(side, r), KEY.debate_conviction(side, r),
                                KEY.debate_confidence(side, r), KEY.summary(node), KEY.sentiment(node)));
                        }
                    }
                }
                for (int r = 0; r < PipelineContract.RISK_ROUNDS; r++) {
                    if (node.equals(PipelineContract.riskRoundNodeId(r))) {
                        keys.add(KEY.summary(node));
                        keys.add(KEY.sentiment(node));
                        for (String stance : List.of("aggressive", "conservative", "neutral")) {
                            keys.addAll(List.of(KEY.risk_argument(stance, r), KEY.risk_position(stance, r),
                                KEY.risk_stop(stance, r), KEY.risk_confidence(stance, r)));
                        }
                    }
                }
            }
        }
        return keys;
    }
}
