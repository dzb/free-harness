package com.jujin.harness.app.chat;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.approval.ApprovalDecision;
import com.jujin.harness.agent.approval.ApprovalScope;
import com.jujin.harness.kernel.DataLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 审批决策审计账本 —— append-only JSONL（{@code <dataRoot>/audit/approvals.jsonl}）。
 *
 * <p>为什么需要它：审批是安全相关事实（谁在何时批准/拒绝了什么），日志会轮转、
 * 会话文件会被删除，都需要一份独立、可追溯、不可变的历史。吸收自 solon-ai
 * {@code RememberedApprovals} 的「只记事实」思路，但不复用它把规则写进会话属性的做法
 * ——审计记录不参与权限判定，只写不读。
 *
 * <p><b>隐私边界</b>：工具参数只存指纹（工具名 + 规范化参数的 SHA-256），
 * `modifiedArgs` 只存键名，不存用户输入正文；备注截断后保存（审批理由本身是审计事实）。
 *
 * <p><b>fail-open</b>：写审计失败只打 WARN，绝不阻断审批/续跑——审计是观测面，
 * 不是安全闸；安全闸在 {@code ApprovalScope} / {@code ToolRuntime.preflight}。
 */
public final class ApprovalAudit {

    private static final Logger LOG = LoggerFactory.getLogger(ApprovalAudit.class);

    /** 文件名（{@code audit/} 下的唯一审批账本）。 */
    public static final String FILE = "approvals.jsonl";

    private static final int COMMENT_MAX = 500;
    private static final int REASON_MAX = 300;

    private final Path file;

    public ApprovalAudit() {
        this(DataLayout.auditDir().resolve(FILE));
    }

    /** 测试/自定义落点。 */
    public ApprovalAudit(Path file) {
        if (file == null) throw new IllegalArgumentException("审计文件路径不能为空");
        this.file = file;
    }

    public Path file() {
        return file;
    }

    /** 批次挂起（审批卡生成）。 */
    public void batchOpen(String sessionId, String user, String account,
                          ChatHitlStore.Pending pending) {
        var event = base("batch_open", sessionId, user, account, pending);
        var calls = new ArrayList<Map<String, Object>>();
        for (var c : pending.calls()) {
            var one = new LinkedHashMap<String, Object>();
            one.put("callId", c.toolCallId());
            one.put("tool", c.toolName());
            one.put("fingerprint", fingerprint(c.toolName(), c.toolArgsJson()));
            one.put("reason", truncate(c.reason(), REASON_MAX));
            one.put("alwaysAsk", c.alwaysAsk());
            one.put("readOnly", c.readOnly());
            calls.add(one);
        }
        event.put("calls", calls);
        append(event);
    }

    /**
     * 单张卡的决策。
     *
     * @param pending 已应用本次决策后的批次（remaining 反映决策后的未决数）
     */
    public void decision(String sessionId, String user, String account,
                         ChatHitlStore.Pending pending, ChatHitlStore.Call call,
                         ApprovalDecision decision, boolean degraded) {
        var event = base("decision", sessionId, user, account, pending);
        event.put("callId", call.toolCallId());
        event.put("tool", call.toolName());
        event.put("fingerprint", fingerprint(call.toolName(), call.toolArgsJson()));
        event.put("action", decision.action().name().toLowerCase(Locale.ROOT));
        event.put("remember", decision.remember());
        if (!decision.comment().isBlank()) {
            event.put("comment", truncate(decision.comment(), COMMENT_MAX));
        }
        if (!decision.modifiedArgs().isEmpty()) {
            var keys = new ArrayList<>(decision.modifiedArgs().keySet());
            keys.sort(String::compareTo);
            event.put("modifiedKeys", keys);
        }
        event.put("remaining", pending.undecided().size());
        event.put("degraded", degraded);
        append(event);
    }

    /** 本批全部决策齐备（真正进入续跑/降级拒绝）。 */
    public void batchComplete(String sessionId, String user, String account,
                              ChatHitlStore.Pending pending) {
        var event = base("batch_complete", sessionId, user, account, pending);
        long approved = 0;
        long skipped = 0;
        long rejected = 0;
        for (var d : pending.decisions().values()) {
            switch (d.action()) {
                case APPROVE -> approved++;
                case SKIP -> skipped++;
                case REJECT -> rejected++;
            }
        }
        event.put("calls", pending.calls().size());
        event.put("approved", approved);
        event.put("skipped", skipped);
        event.put("rejected", rejected);
        event.put("degraded", pending.degraded());
        append(event);
    }

    private Map<String, Object> base(String event, String sessionId, String user,
                                     String account, ChatHitlStore.Pending pending) {
        var m = new LinkedHashMap<String, Object>();
        m.put("ts", Instant.now().toString());
        m.put("event", event);
        m.put("batchId", pending.batchId());
        m.put("session", sessionId != null && !sessionId.isBlank() ? sessionId : "unknown");
        m.put("user", user != null && !user.isBlank() ? user : "unknown");
        if (account != null && !account.isBlank()) m.put("account", account);
        return m;
    }

    /**
     * 工具调用指纹：工具名 + 规范化参数的 SHA-256（与「总是允许」记忆同口径）。
     * 参数 JSON 解析失败时退化为原文的 SHA-256，仍然不落原文。
     */
    public static String fingerprint(String toolName, String argsJson) {
        try {
            var args = JsonUtils.parseObject(argsJson);
            return ApprovalScope.fingerprint(toolName,
                args != null ? args.toMap() : Map.of());
        } catch (Exception e) {
            return sha256(toolName + "\u0000" + (argsJson == null ? "" : argsJson));
        }
    }

    private static String sha256(String text) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String v = s.strip();
        return v.length() <= max ? v : v.substring(0, max) + "…";
    }

    private synchronized void append(Map<String, Object> event) {
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            String line = JsonUtils.toJson(event) + "\n";
            Files.writeString(file, line, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            try {
                Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | java.io.IOException ignored) {
                // 非 POSIX 或权限设置不支持：保留默认权限（数据根本身是用户私有）
            }
        } catch (Exception e) {
            LOG.warn("审批审计写入失败（不影响审批）: {} — {}", file, e.getMessage());
        }
    }
}
