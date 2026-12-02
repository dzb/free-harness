package com.jujin.harness.app.chat;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * chat 审批挂起态 — HITL 恢复流的会话侧状态。
 *
 * <p>重启存活：挂起单**元数据**（sessionId/toolCallId/toolName/args/reason/createdAt）
 * 原子落盘 {@code sessions/hitl-pending.json}，启动时恢复——审批卡不再 404。
 * 但 face/suspension（执行闭包与对话续跑态）**不可序列化**，重启后恢复的挂起单是
 * **降级态**（face=null）：resume 时返回明确的「服务重启，请重新发起」提示，
 * 而不是 404 或 NPE（2026-11-14 对标 cindy 异步提问卡寿命管理）。
 *
 * <p>保留的是**恢复所需全部状态**（cindy 防御细节 #1：恢复必须复用原 assistant
 * 消息的 tool_call id，不重播已完成轮次）：
 * <ul>
 *   <li>{@code suspension} — 到挂起点为止的完整 LLM 对话（最后一条 = 含 tool_calls 的
 *       assistant 消息），恢复时在其上追加 tool 结果续跑</li>
 *   <li>{@code face} — 挂起时解析出的工具面（含执行闭包，内存引用直接复用，
 *       免去重新解析与序列化难题）</li>
 *   <li>{@code run} — 运行绑定（code/market 等，重建 executor 上下文）</li>
 * </ul>
 * TTL 1 小时：用户一直不批复的挂起单自动过期（对话上下文也早已过时）。
 */
public final class ChatHitlStore {

    private static final Logger LOG = LoggerFactory.getLogger(ChatHitlStore.class);

    /** TTL（毫秒）。 */
    static final long TTL_MS = 60 * 60_000L;

    /** 挂起单。 */
    public record Pending(String sessionId, String toolCallId, String toolName,
                          String toolArgsJson, String reason,
                          com.jujin.harness.agent.ability.AbilityRegistry.ToolFace face,
                          com.jujin.harness.agent.runner.AgentRunner.Suspended suspension,
                          Map<String, Object> run,
                          String createdAt) {
        public boolean expired() {
            return Instant.now().toEpochMilli() - Instant.parse(createdAt).toEpochMilli() > TTL_MS;
        }
    }

    private final Map<String, Pending> pending = new LinkedHashMap<>();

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
                String toolCallId = o.getString("toolCallId");
                if (toolCallId == null) continue;
                var p = new Pending(o.getString("sessionId"), toolCallId,
                    o.getString("toolName"), o.getString("toolArgsJson"),
                    o.getString("reason") != null ? o.getString("reason") : "服务重启，审批上下文丢失",
                    null, null, null, o.getString("createdAt"));
                if (!p.expired()) pending.put(toolCallId, p);
            }
            if (!pending.isEmpty())
                LOG.info("恢复了 {} 张重启前遗留的审批挂起单（降级态——需重新发起）", pending.size());
        } catch (Exception e) {
            LOG.warn("审批挂起单恢复失败（忽略）: {}", e.getMessage());
        }
    }

    private void persist() {
        if (persistFile == null) return;
        try {
            var arr = new java.util.ArrayList<java.util.Map<String, Object>>();
            for (var p : pending.values()) {
                var o = new java.util.LinkedHashMap<String, Object>();
                o.put("sessionId", p.sessionId());
                o.put("toolCallId", p.toolCallId());
                o.put("toolName", p.toolName());
                o.put("toolArgsJson", p.toolArgsJson());
                o.put("reason", p.reason());
                o.put("createdAt", p.createdAt());
                arr.add(o);
            }
            var root = new java.util.LinkedHashMap<String, Object>();
            root.put("pending", arr);
            com.jujin.harness.kernel.AtomicWrite.write(persistFile,
                com.jujin.freeway.commons.json.JsonUtils.toJson(root));
        } catch (Exception e) {
            LOG.debug("审批挂起单落盘失败（不影响内存态）: {}", e.getMessage());
        }
    }

    public synchronized void put(Pending p) {
        // 同会话旧挂起单作废（一会话同时只允许一张在途审批单）
        pending.values().removeIf(old -> java.util.Objects.equals(old.sessionId(), p.sessionId()));
        pending.put(p.toolCallId(), p);
        expire();
        persist();
    }

    public synchronized Pending get(String toolCallId) {
        Pending p = pending.get(toolCallId);
        if (p == null) return null;
        if (p.expired()) {
            pending.remove(toolCallId);
            return null;
        }
        return p;
    }

    public synchronized Pending remove(String toolCallId) {
        Pending p = pending.remove(toolCallId);
        persist();
        return p;
    }

    /**
     * 原子领取（审批恢复专用）：同一挂起单只能被消费一次，防双击/并发恢复把
     * 写工具执行两次。过期单返回 null 并清理。
     */
    public synchronized Pending take(String toolCallId) {
        Pending p = pending.remove(toolCallId);
        if (p != null && p.expired()) {
            persist();
            return null;
        }
        persist();
        return p;
    }

    private void expire() {
        pending.values().removeIf(Pending::expired);
    }
}
