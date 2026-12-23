package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.approval.ApprovalRequest;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.tool.PermissionEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@link AgentRunner.Suspended} ↔ JSON 快照。
 *
 * <p>重启续跑的关键：挂起态不只是「哪张卡待批」，还包括到挂起点为止的完整
 * LLM 对话（最后一条是 assistant tool_calls）、本批调用/预检、工具轨迹、
 * scratchpad 与预算状态。只落卡片的元数据，重启后无法构造合法的续跑请求
 * （缺 tool 消息 / 缺 system prompt / 缺已执行工具的证据）。
 *
 * <p>格式刻意保持纯 JSON 值（Map/List/String/Number/Boolean），不依赖 Java
 * 序列化；读回失败一律返回 null（调用方降级，不阻断启动）。
 */
final class SuspensionCodec {

    private static final Logger LOG = LoggerFactory.getLogger(SuspensionCodec.class);

    private SuspensionCodec() {
    }

    static JsonObject toJson(AgentRunner.Suspended s) {
        var o = JsonUtils.object();
        var messages = JsonUtils.array();
        for (var m : s.messages) {
            if (m != null) messages.add(m);
        }
        o.put("messages", messages);
        o.put("scratchpad", s.scratchpad);
        var used = JsonUtils.array();
        for (String t : s.toolsUsed) used.add(t);
        o.put("toolsUsed", used);

        var trace = JsonUtils.array();
        for (var u : s.toolTrace) {
            var t = JsonUtils.object();
            t.put("tool", u.tool());
            t.put("argsSummary", u.argsSummary());
            t.put("resultSummary", u.resultSummary());
            t.put("elapsedMs", u.elapsedMs());
            t.put("status", u.status() != null ? u.status().name() : null);
            t.put("fullResult", u.fullResult());
            trace.add(t);
        }
        o.put("toolTrace", trace);
        o.put("gaveUp", s.gaveUp);
        o.put("turn", s.turn);
        o.put("elapsedMs", s.elapsedMs);

        var batch = JsonUtils.array();
        for (var c : s.batch) {
            var b = JsonUtils.object();
            b.put("callId", c.callId());
            b.put("toolName", c.toolName());
            b.put("args", c.args() != null ? c.args().toMap() : Map.of());
            b.put("kind", c.kind() != null ? c.kind().name() : null);
            b.put("preflight", c.preflight() != null ? c.preflight().name() : null);
            b.put("reason", c.reason());
            b.put("approvalComment", c.approvalComment());
            b.put("approvalRemember", c.approvalRemember());
            batch.add(b);
        }
        o.put("batch", batch);

        var pending = JsonUtils.array();
        for (var p : s.pendingApprovals) {
            var one = JsonUtils.object();
            one.put("callId", p.callId());
            one.put("toolName", p.toolName());
            one.put("argsJson", p.argsJson());
            one.put("reason", p.reason());
            one.put("readOnly", p.readOnly());
            one.put("alwaysAsk", p.alwaysAsk());
            pending.add(one);
        }
        o.put("pendingApprovals", pending);
        return o;
    }

    static AgentRunner.Suspended fromJson(JsonObject o) {
        if (o == null) return null;
        try {
            var messages = new ArrayList<Map<String, Object>>();
            var ma = o.getArray("messages");
            if (ma != null) {
                for (int i = 0; i < ma.size(); i++) {
                    var jo = ma.getObject(i);
                    if (jo != null) messages.add(jo.toMap());
                }
            }

            var batch = new ArrayList<AgentRunner.SuspendedCall>();
            var ba = o.getArray("batch");
            if (ba != null) {
                for (int i = 0; i < ba.size(); i++) {
                    var b = ba.getObject(i);
                    if (b == null) continue;
                    batch.add(new AgentRunner.SuspendedCall(
                        b.getString("callId"),
                        b.getString("toolName"),
                        b.getObject("args"),
                        AgentRunner.CallKind.valueOf(b.getString("kind")),
                        PermissionEngine.Decision.valueOf(b.getString("preflight")),
                        b.getString("reason"),
                        b.getString("approvalComment") != null ? b.getString("approvalComment") : "",
                        Boolean.TRUE.equals(b.getBoolean("approvalRemember"))));
                }
            }

            var pending = new ArrayList<ApprovalRequest>();
            var pa = o.getArray("pendingApprovals");
            if (pa != null) {
                for (int i = 0; i < pa.size(); i++) {
                    var p = pa.getObject(i);
                    if (p == null) continue;
                    pending.add(new ApprovalRequest(
                        p.getString("callId"),
                        p.getString("toolName"),
                        p.getString("argsJson"),
                        p.getString("reason"),
                        Boolean.TRUE.equals(p.getBoolean("readOnly")),
                        Boolean.TRUE.equals(p.getBoolean("alwaysAsk"))));
                }
            }

            var trace = new ArrayList<AgentRunner.ToolUse>();
            var ta = o.getArray("toolTrace");
            if (ta != null) {
                for (int i = 0; i < ta.size(); i++) {
                    var t = ta.getObject(i);
                    if (t == null) continue;
                    Long elapsed = t.getLong("elapsedMs");
                    trace.add(new AgentRunner.ToolUse(
                        t.getString("tool"),
                        t.getString("argsSummary"),
                        t.getString("resultSummary"),
                        elapsed != null ? elapsed : 0L,
                        AgentRunner.ToolUse.Status.valueOf(t.getString("status")),
                        t.getString("fullResult")));
                }
            }

            String scratchpad = o.getString("scratchpad");
            var used = new ArrayList<String>();
            var ua = o.getArray("toolsUsed");
            if (ua != null) {
                for (int i = 0; i < ua.size(); i++) used.add(ua.getString(i));
            }

            Integer turn = o.getInt("turn");
            Long elapsed = o.getLong("elapsedMs");
            return AgentRunner.Suspended.restore(messages, batch, pending,
                scratchpad != null ? scratchpad : "", used, trace,
                Boolean.TRUE.equals(o.getBoolean("gaveUp")),
                turn != null ? turn : 0, elapsed != null ? elapsed : 0L);
        } catch (Exception e) {
            LOG.warn("审批挂起态反序列化失败（降级为不可续跑）: {}", e.getMessage());
            return null;
        }
    }
}
