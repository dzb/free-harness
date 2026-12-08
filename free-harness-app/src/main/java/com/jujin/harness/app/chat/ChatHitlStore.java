package com.jujin.harness.app.chat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.runner.AgentRunner;

/**
 * chat 审批挂起态 — HITL 恢复流的会话侧状态。
 *
 * <p>2026-12 审批 v2 起按**批次**存储（吸收 solon-ai 批挂起语义）：
 * 一次 assistant 回复里的全部工具调用冻结为一批，用户逐张决策，全部决策齐备后
 * 才原子领取并续跑。这样不会出现“前两个写操作已生效、第三个在等审批”的半批副作用。
 *
 * <p>重启存活：挂起单**元数据**（batchId/sessionId/calls/decisions/createdAt）原子落盘
 * {@code sessions/hitl-pending.json}，启动时恢复——审批卡不再 404。但 suspension
 * （对话消息、工具轨迹）与 run（运行绑定，可能含数据快照）**不可安全序列化**，
 * 重启后恢复的挂起单是**降级态**（suspension=null）：续跑时返回明确的
 * 「服务重启，请重新发起」提示，而不是 404 或 NPE。
 *
 * <p>TTL 1 小时：用户一直不批复的挂起单自动过期（对话上下文也早已过时）。
 */
public final class ChatHitlStore {

    private static final Logger LOG = LoggerFactory.getLogger(ChatHitlStore.class);

    /** TTL（毫秒）。 */
    static final long TTL_MS = 60 * 60_000L;

    /** 单个挂起态快照落盘上限（字符）——超限只落元数据，重启后降级而非撑大审批文件。 */
    static final int SUSPENSION_MAX_CHARS = 8_000_000;

    /** 一张待批卡片的最小事实（与引擎 {@code ApprovalRequest} 同形，便于落盘）。 */
    public record Call(String toolCallId, String toolName, String toolArgsJson,
                       String reason, boolean readOnly, boolean alwaysAsk) {}

    /**
     * 一批挂起单。
     *
     * @param decisions callId → 已提交决策（未决策的 call 不在表里）
     * @param suspension 引擎恢复态；重启恢复时为 null（降级态）
     * @param run        运行绑定；重启恢复时为 null
     */
    public record Pending(String sessionId, String batchId, List<Call> calls,
                          Map<String, ApprovalDecision> decisions,
                          AgentRunner.Suspended suspension,
                          Map<String, Object> run,
                          String createdAt) {
        public Pending {
            calls = calls == null ? List.of() : List.copyOf(calls);
            decisions = decisions == null ? Map.of() : Map.copyOf(decisions);
        }

        public boolean expired() {
            try {
                return Instant.now().toEpochMilli()
                    - Instant.parse(createdAt).toEpochMilli() > TTL_MS;
            } catch (Exception e) {
                return true;
            }
        }

        /** 仍待用户决策的卡片（原顺序）。 */
        public List<Call> undecided() {
            return calls.stream().filter(c -> !decisions.containsKey(c.toolCallId())).toList();
        }

        public boolean complete() {
            return !calls.isEmpty()
                && calls.stream().allMatch(c -> decisions.containsKey(c.toolCallId()));
        }

        public Call call(String toolCallId) {
            for (var c : calls) {
                if (c.toolCallId().equals(toolCallId)) return c;
            }
            return null;
        }

        /** 降级态：重启后丢了 suspension/run，无法续跑。 */
        public boolean degraded() {
            return suspension == null || run == null;
        }
    }

    /**
     * 一次决策的结果。
     *
     * @param pending   决策后的批次（complete=true 时已从内存/文件中移除，仅用于读取归属）
     * @param complete  本批是否已齐备（调用方可以续跑）
     * @param duplicate 同一张卡重复提交（幂等：调用方不应再次续跑）
     */
    public record DecisionResult(Pending pending, boolean complete, boolean duplicate) {}

    private final Map<String, Pending> byBatch = new LinkedHashMap<>();
    private final Map<String, String> callToBatch = new LinkedHashMap<>();

    /** 元数据落盘文件（sessions/hitl-pending.json；AtomicWrite 原子替换）。 */
    private final java.nio.file.Path persistFile;

    private static final String STORE_FILE = "hitl-pending.json";

    public ChatHitlStore() {
        this.persistFile = com.jujin.harness.kernel.DataLayout.sessionsDir().resolve(STORE_FILE);
        loadPersisted();
    }

    /** 测试用：自定义落盘路径（null = 纯内存）。 */
    public ChatHitlStore(java.nio.file.Path persistFile) {
        this.persistFile = persistFile;
        loadPersisted();
    }

    private void loadPersisted() {
        try {
            if (persistFile == null || !java.nio.file.Files.isRegularFile(persistFile)) return;
            var root = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(persistFile));
            var arr = root != null ? root.getArray("pending") : null;
            if (arr == null) return;
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                String batchId = o.getString("batchId");
                String sessionId = o.getString("sessionId");
                if (batchId == null || sessionId == null) continue;
                var calls = new ArrayList<Call>();
                var callArr = o.getArray("calls");
                if (callArr != null) {
                    for (int j = 0; j < callArr.size(); j++) {
                        var c = callArr.getObject(j);
                        String callId = c.getString("toolCallId");
                        String tool = c.getString("toolName");
                        if (callId == null || tool == null) continue;
                        calls.add(new Call(callId, tool,
                            c.getString("toolArgsJson") != null ? c.getString("toolArgsJson") : "{}",
                            c.getString("reason") != null ? c.getString("reason") : "服务重启，审批上下文丢失",
                            Boolean.TRUE.equals(c.getBoolean("readOnly")),
                            Boolean.TRUE.equals(c.getBoolean("alwaysAsk"))));
                    }
                }
                var decisions = new LinkedHashMap<String, ApprovalDecision>();
                var decObj = o.getObject("decisions");
                if (decObj != null) {
                    for (String callId : decObj.keySet()) {
                        var d = decObj.getObject(callId);
                        if (d == null) continue;
                        try {
                            decisions.put(callId, new ApprovalDecision(
                                com.jujin.harness.agent.approval.ApprovalAction.parse(
                                    d.getString("action")),
                                d.getString("comment") != null ? d.getString("comment") : "",
                                Boolean.TRUE.equals(d.getBoolean("remember")),
                                d.getObject("modifiedArgs") != null
                                    ? d.getObject("modifiedArgs").toMap() : Map.of()));
                        } catch (Exception e) {
                            // 单条坏决策跳过：该卡回到未决状态，用户重新批复即可
                        }
                    }
                }
                var suspension = SuspensionCodec.fromJson(o.getObject("suspension"));
                Map<String, Object> run = o.getObject("run") != null
                    ? o.getObject("run").toMap() : null;
                var p = new Pending(sessionId, batchId, calls, decisions, suspension, run,
                    o.getString("createdAt") != null ? o.getString("createdAt")
                        : Instant.now().toString());
                if (!p.expired()) {
                    byBatch.put(batchId, p);
                    for (var c : p.calls()) callToBatch.put(c.toolCallId(), batchId);
                }
            }
            if (!byBatch.isEmpty()) {
                long resumable = byBatch.values().stream().filter(p -> !p.degraded()).count();
                LOG.info("恢复了 {} 批重启前遗留的审批挂起单（{} 批可直接续跑，{} 批降级）",
                    byBatch.size(), resumable, byBatch.size() - resumable);
            }
        } catch (Exception e) {
            LOG.warn("审批挂起单恢复失败（忽略）: {}", e.getMessage());
        }
    }

    private void persist() {
        if (persistFile == null) return;
        try {
            var arr = new ArrayList<Map<String, Object>>();
            for (var p : byBatch.values()) {
                var o = new LinkedHashMap<String, Object>();
                o.put("sessionId", p.sessionId());
                o.put("batchId", p.batchId());
                o.put("createdAt", p.createdAt());
                if (p.run() != null) o.put("run", p.run());
                if (p.suspension() != null) {
                    try {
                        var sj = SuspensionCodec.toJson(p.suspension());
                        String sjJson = com.jujin.freeway.commons.json.JsonUtils.toJson(sj);
                        if (sjJson != null && sjJson.length() > SUSPENSION_MAX_CHARS) {
                            LOG.warn("审批挂起态过大 ({} chars > {}) — 仅落元数据，重启后续跑降级: {}",
                                sjJson.length(), SUSPENSION_MAX_CHARS, p.batchId());
                        } else {
                            o.put("suspension", sj);
                        }
                    } catch (Exception e) {
                        // 单个批次快照坏了不能拖垮整份挂起索引（决策元数据必须落盘）
                        LOG.warn("审批挂起态序列化失败 — 仅落元数据: {} ({})",
                            p.batchId(), e.getMessage());
                    }
                }
                var calls = new ArrayList<Map<String, Object>>();
                for (var c : p.calls()) {
                    var co = new LinkedHashMap<String, Object>();
                    co.put("toolCallId", c.toolCallId());
                    co.put("toolName", c.toolName());
                    co.put("toolArgsJson", c.toolArgsJson());
                    co.put("reason", c.reason());
                    co.put("readOnly", c.readOnly());
                    co.put("alwaysAsk", c.alwaysAsk());
                    calls.add(co);
                }
                o.put("calls", calls);
                var decisions = new LinkedHashMap<String, Object>();
                for (var e : p.decisions().entrySet()) {
                    var d = e.getValue();
                    var dobj = new LinkedHashMap<String, Object>();
                    dobj.put("action", d.action().name().toLowerCase(java.util.Locale.ROOT));
                    dobj.put("comment", d.comment());
                    dobj.put("remember", d.remember());
                    if (!d.modifiedArgs().isEmpty()) dobj.put("modifiedArgs", d.modifiedArgs());
                    decisions.put(e.getKey(), dobj);
                }
                o.put("decisions", decisions);
                arr.add(o);
            }
            var root = new LinkedHashMap<String, Object>();
            root.put("pending", arr);
            com.jujin.harness.kernel.AtomicWrite.write(persistFile,
                com.jujin.freeway.commons.json.JsonUtils.toJson(root));
            try {
                java.nio.file.Files.setPosixFilePermissions(persistFile,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | java.io.IOException ignored) {
                // 非 POSIX 或权限设置不支持：数据根本身是用户私有
            }
        } catch (Exception e) {
            LOG.debug("审批挂起单落盘失败（不影响内存态）: {}", e.getMessage());
        }
    }

    /** 登记一批挂起单；同会话旧批次作废（一会话同时只允许一批在途审批）。 */
    public synchronized void put(Pending p) {
        removeBatchesOfSession(p.sessionId());
        byBatch.put(p.batchId(), p);
        for (var c : p.calls()) callToBatch.put(c.toolCallId(), p.batchId());
        expire();
        persist();
    }

    /** 按 callId 查所属批次（兼容旧 API）。 */
    public synchronized Pending get(String toolCallId) {
        String batchId = callToBatch.get(toolCallId);
        Pending p = batchId != null ? byBatch.get(batchId) : null;
        if (p != null && p.expired()) {
            removeBatch(p.batchId());
            p = null;
        }
        return p;
    }

    public synchronized Pending getBatch(String batchId) {
        Pending p = byBatch.get(batchId);
        if (p != null && p.expired()) {
            removeBatch(batchId);
            return null;
        }
        return p;
    }

    public synchronized List<Pending> list(String sessionId) {
        expire();
        return byBatch.values().stream()
            .filter(p -> sessionId == null || sessionId.equals(p.sessionId()))
            .toList();
    }

    /**
     * 记录一张卡的决策。
     *
     * @return null = 卡不存在/会话不匹配/已过期；duplicate=true = 同一张卡重复提交
     *         （幂等，调用方不应再次续跑）；complete=true = 本批已齐备且已原子移出
     */
    public synchronized DecisionResult decide(String sessionId, String toolCallId,
                                              ApprovalDecision decision) {
        Pending p = get(toolCallId);
        if (p == null) return null;
        if (sessionId == null || !sessionId.equals(p.sessionId())) return null;
        if (p.call(toolCallId) == null) return null;
        if (p.decisions().containsKey(toolCallId)) {
            return new DecisionResult(p, false, true);
        }
        var next = new LinkedHashMap<>(p.decisions());
        next.put(toolCallId, decision);
        var updated = new Pending(p.sessionId(), p.batchId(), p.calls(), next,
            p.suspension(), p.run(), p.createdAt());
        if (updated.complete()) {
            removeBatch(updated.batchId());
            persist();
            return new DecisionResult(updated, true, false);
        }
        byBatch.put(updated.batchId(), updated);
        persist();
        return new DecisionResult(updated, false, false);
    }

    private void removeBatch(String batchId) {
        var removed = byBatch.remove(batchId);
        if (removed != null) {
            for (var c : removed.calls()) callToBatch.remove(c.toolCallId());
        }
    }

    /** 删除某会话的全部挂起批次（清空/删除会话时用；调用方需先确认没有活跃运行）。 */
    public synchronized void removeSession(String sessionId) {
        removeBatchesOfSession(sessionId);
        persist();
    }

    private void removeBatchesOfSession(String sessionId) {
        var ids = new LinkedHashSet<String>();
        for (var p : byBatch.values()) {
            if (java.util.Objects.equals(p.sessionId(), sessionId)) ids.add(p.batchId());
        }
        for (String id : ids) removeBatch(id);
    }

    private void expire() {
        var ids = new ArrayList<String>();
        for (var p : byBatch.values()) {
            if (p.expired()) ids.add(p.batchId());
        }
        for (String id : ids) removeBatch(id);
    }
}
