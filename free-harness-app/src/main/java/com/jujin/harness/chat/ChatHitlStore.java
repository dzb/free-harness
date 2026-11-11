package com.jujin.harness.chat;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * chat 审批挂起态 — HITL 恢复流的会话侧状态（内存态；重启即失，挂起单自然过期）。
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

    public synchronized void put(Pending p) {
        // 同会话旧挂起单作废（一会话同时只允许一张在途审批单）
        pending.values().removeIf(old -> old.sessionId().equals(p.sessionId()));
        pending.put(p.toolCallId(), p);
        expire();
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
        return pending.remove(toolCallId);
    }

    private void expire() {
        pending.values().removeIf(Pending::expired);
    }
}
