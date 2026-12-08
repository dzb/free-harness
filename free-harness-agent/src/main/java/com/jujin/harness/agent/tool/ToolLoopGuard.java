package com.jujin.harness.agent.tool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 工具死循环守卫 — 四层判定，吸收自 cindy `maker-core/agents/shared/loop-guard.ts`
 *（阈值全部来自真实事故实锤，见评估文档"五·补2"节）。
 *
 * <p>设计语义：本守卫**不做任何 IO、不发复核**——只按调用历史给出判定，由调用方
 * （未来 cortex 循环 / 诊断管线）决定中断、复核或放行。判定是增量的：每次工具
 * 结果到达时调 {@link #onResult}，拿一个 verdict。</p>
 *
 * <h3>四层判据</h3>
 * <ol>
 *   <li><b>快路径</b>：连续 {@link #CONSECUTIVE_LIMIT} 次 name+input+output 一字不差（非节奏）</li>
 *   <li><b>滑窗</b>：name+input 指纹（不含 output）滑窗 {@link #WINDOW_SIZE} 内
 *       distinct ≤ {@link #WINDOW_DISTINCT_LIMIT} — 抓 output 每次都变的重复与 ABAB ping-pong</li>
 *   <li><b>轮转</b>：{@link #ROTATION_WINDOW_SIZE} 窗 distinct ≤ {@link #ROTATION_DISTINCT_LIMIT}
 *       — 抓 ABCDABCD…（实锤：xai/grok 单 turn 在 4 个 Grep 里轮转 1000+ 次，第 2 层漏网）</li>
 *   <li><b>契约错误</b>：同工具+同类错误连续 {@link #CONTRACT_CONSECUTIVE_LIMIT} 次
 *       — malformed 参数每次 input 都不同→指纹恒新，1-3 层全漏（实锤：xai/grok 单 session
 *       16 次 Edit 缺 file_path，old/new_string 各不相同）</li>
 * </ol>
 *
 * <h3>排除与上限</h3>
 * <ul>
 *   <li><b>节奏排除</b>：本次结果距上次结果 ≥{@link #PACED_INTERVAL_MS} = 在等外部进度
 *       （查 CI、sleep 后再查），不计入 1-3 层——模型可能一次发多条相同等待命令再排队，
 *       发出时刻挨着但每条实际等了很久。最终上限不受节奏豁免。</li>
 *   <li><b>纯读侦查白名单</b>：全程无写入、只读调用 ≥{@link #STABLE_READ_WINDOW_SIZE} 次、
 *       distinct 指纹 ≤{@link #STABLE_READ_DISTINCT_LIMIT}、有指纹重复
 *       ≥{@link #STABLE_READ_MIN_REPEATS} 次 = 合法深度排查，第 2 层不判（第 3/4 层仍判）</li>
 *   <li><b>最终上限</b>：非节奏完全相同调用连续 {@link #FINAL_CONSECUTIVE_LIMIT} 次、
 *       相同结果持续 {@link #FINAL_STREAK_MS} → 不经复核直接 hard stop</li>
 *   <li><b>工具排除</b>：长轮询工具（查 job 状态等）的重复是业务语义，不参与任何层判定</li>
 * </ul>
 */
public final class ToolLoopGuard {

    // ── 阈值（cindy 实锤值）─────────────────────────────────
    public static final int CONSECUTIVE_LIMIT = 4;
    public static final int WINDOW_SIZE = 12;
    public static final int WINDOW_DISTINCT_LIMIT = 2;
    public static final int ROTATION_WINDOW_SIZE = 16;
    public static final int ROTATION_DISTINCT_LIMIT = 4;
    public static final int CONTRACT_CONSECUTIVE_LIMIT = 3;
    public static final long PACED_INTERVAL_MS = 30_000;
    public static final int FINAL_CONSECUTIVE_LIMIT = 30;
    public static final long FINAL_STREAK_MS = 60 * 60_000L;
    public static final int STABLE_READ_WINDOW_SIZE = 128;
    public static final int STABLE_READ_DISTINCT_LIMIT = 32;
    public static final int STABLE_READ_MIN_REPEATS = 4;

    /** 参与契约错误分类的输出长度上限（长成功输出可能恰好含错误文案，长度门防误判）。 */
    public static final int CONTRACT_ERROR_MAX_OUTPUT_LENGTH = 600;
    /** evidence() 保留的原始调用条数上限（复核 prompt 体量护栏）。 */
    public static final int EVIDENCE_TRAIL_SIZE = 12;

    // ── 判定 ────────────────────────────────────────────────

    public enum Kind { OK, SUSPECTED, HARD }

    /**
     * 判定结果。
     *
     * @param kind   OK=继续；SUSPECTED=疑似循环（调用方可转复核或计数）；HARD=立即中断
     * @param reason 触发层级与证据描述（SUSPECTED/HARD 时非空）
     * @param tool   触发工具名
     * @param count  触发判据的重复计数
     */
    public record Verdict(Kind kind, String reason, String tool, int count) {
        public static final Verdict OK = new Verdict(Kind.OK, null, null, 0);
        static Verdict suspected(String reason, String tool, int count) {
            return new Verdict(Kind.SUSPECTED, reason, tool, count);
        }
        static Verdict hard(String reason, String tool, int count) {
            return new Verdict(Kind.HARD, reason, tool, count);
        }
    }

    /** 一次普通工具调用（结果已到达）。 */
    public record Call(String tool, String input, String output, long resultAtMs,
                       boolean isWrite, String errorCategory) {}

    // ── 状态 ────────────────────────────────────────────────
    /** 长轮询/合法重复工具：不参与任何层判定。 */
    private final Set<String> excludedTools = new HashSet<>();

    private final Deque<Fingerprint> window = new ArrayDeque<>();
    /** 原始调用证据（有界，evidence() 用——复核层要看真实 input/output，不是指纹串）。 */
    private final ArrayDeque<Call> evidenceTrail = new ArrayDeque<>();
    private final Map<String, Integer> fingerprintCounts = new HashMap<>();
    private final Set<String> seenReadFingerprints = new HashSet<>();
    private int readCallsTotal;
    private boolean sawWriteEver;
    private String lastFullFingerprint;
    private int consecutiveFull;
    private String identicalStreakFp;
    private long identicalStreakSinceMs = Long.MIN_VALUE;
    private long lastResultAtMs = Long.MIN_VALUE;
    private String lastErrorKey;
    private int consecutiveContractErrors;

    /** name+input 指纹（第 2/3 层与白名单用，不含 output）。 */
    private record Fingerprint(String fp, long atMs) {}

    /**
     * 记录一次工具结果并判定。
     *
     * @param errorCategory 失败的可归类错误（如 missing_required_field）；成功传 null。
     *                      认不出的类别传 "other"——不参与契约熔断，防误伤。
     */
    public Verdict onResult(Call call) {
        if (call == null || excludedTools.contains(call.tool())) {
            return Verdict.OK;
        }
        evidenceTrail.addLast(call);
        while (evidenceTrail.size() > EVIDENCE_TRAIL_SIZE) evidenceTrail.removeFirst();
        String fullFp = call.tool() + "\u0000" + call.input() + "\u0000"
            + (call.output() != null ? call.output() : "");
        String inputFp = call.tool() + "\u0000" + call.input();
        boolean read = !call.isWrite();   // 只读 = ToolDef.readOnly（由 ToolRuntime 传入），不再按名字猜

        // ── 节奏判定（先于 1-3 层；最终上限不受节奏豁免）──
        boolean paced = lastResultAtMs != Long.MIN_VALUE
            && call.resultAtMs() - lastResultAtMs >= PACED_INTERVAL_MS;
        lastResultAtMs = call.resultAtMs();

        // ── 最终上限（hard，不经复核、不受节奏豁免）──
        if (fullFp.equals(lastFullFingerprint)) {
            consecutiveFull++;
            if (!fullFp.equals(identicalStreakFp)) {
                identicalStreakFp = fullFp;
                identicalStreakSinceMs = call.resultAtMs();
            }
            if (consecutiveFull >= FINAL_CONSECUTIVE_LIMIT)
                return Verdict.hard("非节奏完全相同调用连续 " + consecutiveFull + " 次",
                    call.tool(), consecutiveFull);
            if (call.resultAtMs() - identicalStreakSinceMs >= FINAL_STREAK_MS)
                return Verdict.hard("完全相同结果持续超过 " + FINAL_STREAK_MS / 60_000 + " 分钟",
                    call.tool(), consecutiveFull);
        } else {
            consecutiveFull = 1;
            identicalStreakFp = fullFp;
            identicalStreakSinceMs = call.resultAtMs();
        }
        lastFullFingerprint = fullFp;

        // ── 第 1 层：连续一字不差（非节奏才计）──
        if (!paced && consecutiveFull >= CONSECUTIVE_LIMIT)
            return Verdict.suspected("连续 " + consecutiveFull + " 次 name+input+output 完全相同",
                call.tool(), consecutiveFull);

        // ── 第 4 层：契约错误（节奏豁免不适用——错就是错）──
        if (call.errorCategory() != null && !"other".equals(call.errorCategory())
            && (call.output() == null || call.output().length() <= CONTRACT_ERROR_MAX_OUTPUT_LENGTH)) {
            String errKey = call.tool() + "\u0000" + call.errorCategory();
            if (errKey.equals(lastErrorKey)) {
                consecutiveContractErrors++;
            } else {
                lastErrorKey = errKey;
                consecutiveContractErrors = 1;
            }
            if (consecutiveContractErrors >= CONTRACT_CONSECUTIVE_LIMIT)
                return Verdict.suspected("同工具同类契约错误连续 " + consecutiveContractErrors
                        + " 次（" + call.errorCategory() + "）",
                    call.tool(), consecutiveContractErrors);
        } else {
            consecutiveContractErrors = 0;
            lastErrorKey = null;
        }

        // ── 滑窗维护（第 2/3 层 + 白名单共用指纹统计）──
        window.addLast(new Fingerprint(inputFp, call.resultAtMs()));
        fingerprintCounts.merge(inputFp, 1, Integer::sum);
        if (read) { seenReadFingerprints.add(inputFp); readCallsTotal++; }
        if (call.isWrite()) sawWriteEver = true;
        while (window.size() > ROTATION_WINDOW_SIZE) {
            Fingerprint oldest = window.removeFirst();
            int left = fingerprintCounts.merge(oldest.fp(), -1, Integer::sum);
            if (left <= 0) fingerprintCounts.remove(oldest.fp());
        }

        // ── 纯读侦查白名单：全程无写入 + 大量只读 + 少 distinct + 有重复 ──
        boolean stableInvestigation = !sawWriteEver
            && readCallsTotal >= STABLE_READ_WINDOW_SIZE
            && seenReadFingerprints.size() <= STABLE_READ_DISTINCT_LIMIT
            && hasRepeatedFingerprint();

        int windowDistinct = fingerprintCounts.size();

        // ── 第 2 层：滑窗 distinct（窗口满 + 未豁免）──
        if (!paced && window.size() >= WINDOW_SIZE
            && windowDistinct <= WINDOW_DISTINCT_LIMIT && !stableInvestigation)
            return Verdict.suspected("滑窗 " + WINDOW_SIZE + " 内仅 " + windowDistinct
                + " 种调用（ping-pong/重复）", call.tool(), windowDistinct);

        // ── 第 3 层：轮转（窗口满 + distinct 高于第 2 层上限但低于轮转上限）──
        if (!paced && window.size() >= ROTATION_WINDOW_SIZE
            && windowDistinct > WINDOW_DISTINCT_LIMIT
            && windowDistinct <= ROTATION_DISTINCT_LIMIT && !stableInvestigation)
            return Verdict.suspected("轮转窗口 " + ROTATION_WINDOW_SIZE + " 内仅 " + windowDistinct
                + " 种调用（3-4 调用轮转）", call.tool(), windowDistinct);

        return Verdict.OK;
    }

    /** 排除工具（长轮询等合法重复）；排除项不参与守卫状态与证据。 */
    public ToolLoopGuard excludeTools(String... toolNames) {
        if (toolNames != null) {
            for (String name : toolNames) {
                if (name != null && !name.isBlank()) excludedTools.add(name);
            }
        }
        return this;
    }

    private boolean hasRepeatedFingerprint() {
        for (int c : fingerprintCounts.values())
            if (c >= STABLE_READ_MIN_REPEATS) return true;
        return false;
    }

    /** 证据包（复核层用）：最近原始调用旧→新（真实 tool/input/output，非指纹串）。 */
    public List<Call> evidence() {
        return new ArrayList<>(evidenceTrail);
    }

    /** 重置全部状态（新任务/新 turn）。 */
    public void reset() {
        window.clear();
        evidenceTrail.clear();
        fingerprintCounts.clear();
        seenReadFingerprints.clear();
        readCallsTotal = 0;
        sawWriteEver = false;
        lastFullFingerprint = null;
        consecutiveFull = 0;
        lastErrorKey = null;
        consecutiveContractErrors = 0;
        lastResultAtMs = Long.MIN_VALUE;
        identicalStreakFp = null;
        identicalStreakSinceMs = Long.MIN_VALUE;
    }
}
