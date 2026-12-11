package com.jujin.harness.app.tui;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;
import org.jline.terminal.Terminal;
import org.jline.utils.AttributedStringBuilder;

import com.jujin.harness.app.chat.ChatAgent;

/**
 * 审批交互视图（B5c-2 从 TuiMain 外移）：卡片渲染、逐张/批量决策、快速回复、
 * 参数编辑与续跑流消费。输出/卡片字段/partial-complete-quit-edit-alwaysAsk 行为不变。
 */
final class TuiApprovalView {

    private final TuiApiClient api;
    private final TuiSessionState state;
    /** 构造后由 TuiMain 接线（chatView 的 ApprovalHandler 也指回本视图）。 */
    private TuiChatView chatView;
    /** JLine reader：main 建好后注入（编辑参数/阻塞询问用）。 */
    private LineReader reader;

    TuiApprovalView(TuiApiClient api, TuiSessionState state) {
        this.api = api;
        this.state = state;
    }

    void setChatView(TuiChatView chatView) {
        this.chatView = chatView;
    }

    void setReader(LineReader reader) {
        this.reader = reader;
    }

    /** 快速回复（弹窗挂起后的回退通道）：y/a/s/n 处理第一张卡，q 取消。 */
    void respondPending(String input, Terminal terminal) throws Exception {
        String action = approvalActionOf(input);
        if (action == null || "quit".equals(action)) return;
        if ("view".equals(action)) {
            TuiTerminal.dim(terminal, "  输入 /approvals 查看审批卡与完整参数");
            return;
        }
        String callId = state.pendingCallId();
        String sessionId = state.pendingSessionId() == null ? "" : state.pendingSessionId();
        boolean remember = "approve-remember".equals(action);
        String wire = "approve".equals(action) || remember ? "approve" : action;
        var resp = submitDecision(sessionId, callId, wire, remember, commentOf(action), null,
            terminal);
        if ("APPROVAL_REQUEST".equals(TuiJson.str(resp, "type"))) {
            renderApproval(resp, terminal);
        } else {
            state.setPendingCallId(null);
            state.setPendingSessionId(null);
            if (!state.decisionStreamRendered()) chatView.renderChat(resp, terminal, false);
        }
    }

    // ── 审批交互（JLine 阻塞式；批卡片逐张/批量决策）──────────────

    /**
     * 单字符/单词审批输入 → 动作。
     *
     * @return approve | approve-remember | reject | skip | view | quit | null
     */
    static String approvalActionOf(String input) {
        if (input == null) return null;
        String s = input.strip().toLowerCase();
        if (s.isEmpty()) return null;
        return switch (s) {
            case "y", "yes", "approve", "allow", "approve!" -> "approve";
            case "a", "always" -> "approve-remember";
            case "n", "no", "reject", "deny", "x" -> "reject";
            case "s", "skip" -> "skip";
            case "e", "edit" -> "edit";
            case "v", "view" -> "view";
            case "q", "quit", "later" -> "quit";
            default -> null;
        };
    }

    /** 响应里的卡片列表（新协议 cards；旧协议单卡字段回退）。 */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> approvalCards(Map<String, Object> resp) {
        Object raw = resp.get("cards");
        if (raw instanceof List<?> list && !list.isEmpty()) {
            var out = new ArrayList<Map<String, Object>>();
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) out.add((Map<String, Object>) m);
            }
            if (!out.isEmpty()) return out;
        }
        String callId = TuiJson.str(resp, "toolCallId");
        if (callId.isBlank()) return List.of();
        var one = new LinkedHashMap<String, Object>();
        one.put("callId", callId);
        one.put("toolCallId", callId);
        one.put("toolName", TuiJson.str(resp, "toolName"));
        one.put("title", TuiJson.str(resp, "toolName"));
        one.put("summary", TuiJson.str(resp, "toolArgsJson"));
        one.put("argsJson", TuiJson.str(resp, "toolArgsJson"));
        one.put("reason", "");
        one.put("alwaysAsk", false);
        return List.of(one);
    }

    void renderApproval(Map<String, Object> resp, Terminal terminal) throws Exception {
        var cards = approvalCards(resp);
        if (cards.isEmpty()) {
            TuiTerminal.dim(terminal, "  审批单为空（可能已被处理）");
            return;
        }
        approvalFlow(TuiJson.str(resp, "sessionId"), cards, terminal, 0);
    }

    private void approvalFlow(String sessionId, List<Map<String, Object>> cards,
                              Terminal terminal, int depth) throws Exception {
        if (depth > 4) {
            TuiTerminal.dim(terminal, "  审批嵌套过深，已停止自动处理；输入 /approvals 继续");
            markPending(sessionId, cards, terminal);
            return;
        }
        if (cards.size() > 1) {
            printApprovalCards(cards, terminal);
            while (true) {
                String line = askApproval("  共 " + cards.size()
                    + " 张 · [Y]全部批准 [A]全部记住 [i]逐项 [S]全部跳过 [N]全部拒绝 [q]稍后 > ",
                    terminal);
                if (line.strip().equalsIgnoreCase("i")) {
                    var last = applyPerCard(sessionId, cards, terminal);
                    finishApproval(sessionId, last, terminal, depth);
                    return;
                }
                String act = approvalActionOf(line);
                if (act == null) { TuiTerminal.dim(terminal, "  请输入 Y/A/i/S/N/q"); continue; }
                if ("quit".equals(act)) { markPending(sessionId, cards, terminal); return; }
                if ("view".equals(act)) { printApprovalCards(cards, terminal); continue; }
                if ("approve".equals(act) || "approve-remember".equals(act)
                    || "skip".equals(act) || "reject".equals(act)) {
                    var last = applyToAll(sessionId, cards, act, terminal);
                    finishApproval(sessionId, last, terminal, depth);
                    return;
                }
            }
        }
        var last = applyPerCard(sessionId, cards, terminal);
        finishApproval(sessionId, last, terminal, depth);
    }

    /** 全部应用同一个动作；返回最后一次响应（中间响应都是剩余卡片）。 */
    private Map<String, Object> applyToAll(String sessionId, List<Map<String, Object>> cards,
                                           String act, Terminal terminal) throws Exception {
        Map<String, Object> last = null;
        for (var card : cards) {
            boolean remember = "approve-remember".equals(act) && !alwaysAsk(card);
            if ("approve-remember".equals(act) && alwaysAsk(card)) {
                TuiTerminal.dim(terminal, "  ⚠ " + toolOf(card) + " 是高风险操作，不支持总是允许（本次按批准执行）");
            }
            String wire = "approve".equals(act) || "approve-remember".equals(act) ? "approve" : act;
            ack(act, toolOf(card), terminal);
            last = submitDecision(sessionId, callOf(card), wire, remember, commentOf(act), null,
                terminal);
            if (!"APPROVAL_REQUEST".equals(TuiJson.str(last, "type"))) return last;
        }
        return last;
    }

    private Map<String, Object> applyPerCard(String sessionId, List<Map<String, Object>> cards,
                                             Terminal terminal) throws Exception {
        Map<String, Object> last = null;
        var modified = new LinkedHashMap<String, Map<String, Object>>();
        for (int i = 0; i < cards.size(); i++) {
            var card = cards.get(i);
            printApprovalCard(card, i + 1, cards.size(), terminal);
            while (true) {
                var edited = modified.get(callOf(card));
                if (edited != null) {
                    TuiTerminal.dim(terminal, "    参数已修改（" + edited.size() + " 个键）；批准将使用修改值");
                }
                String line = askApproval(
                    "  [y]批准 [a]总是允许 [e]改参数 [s]跳过 [n]拒绝 [v]查看 [q]稍后 > ",
                    terminal);
                String act = approvalActionOf(line);
                if (act == null) { TuiTerminal.dim(terminal, "  请输入 y/a/e/s/n/v/q"); continue; }
                if ("quit".equals(act)) { markPending(sessionId, cards, terminal); return null; }
                if ("view".equals(act)) {
                    TuiTerminal.dim(terminal, "    参数: " + (edited != null
                        ? TuiJson.Json.write(edited) : TuiJson.str(card, "argsJson")));
                    continue;
                }
                if ("edit".equals(act)) {
                    editCardArgs(card, modified, terminal);
                    continue;
                }
                boolean remember = "approve-remember".equals(act);
                if (remember && alwaysAsk(card)) {
                    TuiTerminal.dim(terminal, "  ⚠ 高风险操作不支持总是允许；本次只按批准执行");
                    remember = false;
                }
                String wire = "approve".equals(act) || "approve-remember".equals(act) ? "approve" : act;
                ack(act, toolOf(card), terminal);
                last = submitDecision(sessionId, callOf(card), wire, remember, commentOf(act),
                    modified.get(callOf(card)), terminal);
                break;
            }
            if (!"APPROVAL_REQUEST".equals(TuiJson.str(last, "type"))) return last;
        }
        return last;
    }

    /**
     * 在 JLine 行编辑里修改参数 JSON（预填当前值；空输入取消）。
     * 只接受 JSON 对象——数组/标量/非法 JSON 一律不改，避免把坏参数送进工具。
     */
    private void editCardArgs(Map<String, Object> card,
                              Map<String, Map<String, Object>> modified,
                              Terminal terminal) {
        String callId = callOf(card);
        String current = modified.containsKey(callId)
            ? TuiJson.Json.write(modified.get(callId)) : TuiJson.str(card, "argsJson");
        if (current.isBlank()) current = "{}";
        TuiTerminal.dim(terminal, "  修改参数 JSON（回车保存，空行取消）；未改的键保留原值，置 null 清空该键");
        String line;
        try {
            line = reader != null ? reader.readLine("  > ", null, current) : null;
        } catch (UserInterruptException | EndOfFileException e) {
            line = null;
        }
        if (line == null || line.isBlank()) {
            TuiTerminal.dim(terminal, "  已取消修改");
            return;
        }
        try {
            var parsed = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
            if (parsed == null) {
                TuiTerminal.err(terminal, "参数必须是 JSON 对象（示例：{\"code\":\"600519\"}）");
                return;
            }
            var obj = parsed.toMap();
            modified.put(callId, obj);
            TuiTerminal.dim(terminal, "  ✓ 已修改 " + obj.size() + " 个参数；批准时将使用修改后的值");
        } catch (Exception e) {
            TuiTerminal.err(terminal, "JSON 解析失败: " + e.getMessage());
        }
    }

    private void finishApproval(String sessionId, Map<String, Object> last, Terminal terminal,
                                int depth) throws Exception {
        if (last == null) return;
        if ("APPROVAL_REQUEST".equals(TuiJson.str(last, "type"))) {
            var next = approvalCards(last);
            if (next.isEmpty()) {
                TuiTerminal.dim(terminal, "  审批已提交，等待恢复…");
                return;
            }
            // 新一批（续跑中再次触发）——继续走审批
            approvalFlow(TuiJson.str(last, "sessionId"), next, terminal, depth + 1);
            return;
        }
        state.setPendingCallId(null);
        state.setPendingSessionId(null);
        if (!state.decisionStreamRendered()) chatView.renderChat(last, terminal, false);
    }

    /**
     * 提交单卡决策并消费恢复 SSE。
     * 未齐备的批次只返回剩余卡；最后一张卡才进入流式续跑。
     */
    private Map<String, Object> submitDecision(String sessionId, String callId, String action,
                                               boolean remember, String comment,
                                               Map<String, Object> modifiedArgs,
                                               Terminal terminal) throws Exception {
        var body = new LinkedHashMap<String, Object>();
        body.put("sessionId", sessionId == null ? "" : sessionId);
        body.put("toolCallId", callId);
        body.put("decision", action);
        body.put("userId", ChatAgent.DEFAULT_USER_ID);
        body.put("accountId", state.activeAccountId());
        if (remember) body.put("remember", true);
        if (comment != null && !comment.isBlank()) body.put("comment", comment);
        if (modifiedArgs != null && !modifiedArgs.isEmpty()) {
            body.put("modifiedArgs", modifiedArgs);
        }
        state.setDecisionStreamRendered(false);
        var resp = api.postStream("/api/chat/hitl/respond?stream=1", body,
            Duration.ofMinutes(30));
        if (resp.statusCode() != 200) {
            String errorBody;
            try (var in = resp.body()) {
                errorBody = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            return Map.of("type", "ERROR",
                "text", "审批失败：HTTP " + resp.statusCode()
                    + (errorBody.isBlank() ? "" : "（" + errorBody.strip() + "）"));
        }
        // 跨版本兼容：旧后端忽略 ?stream=1，仍返回 application/json。
        String contentType = resp.headers().firstValue("Content-Type").orElse("").toLowerCase();
        if (!contentType.contains("text/event-stream")) {
            String raw;
            try (var in = resp.body()) {
                raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (raw.isBlank()) {
                return Map.of("type", "ERROR", "text", "审批恢复没有返回内容");
            }
            var parsed = TuiJson.Json.parse(raw);
            if (parsed.isEmpty()) {
                return Map.of("type", "ERROR", "text", "审批恢复返回无法解析");
            }
            return parsed;
        }
        var waiter = new TuiChatView.SpinWaiter(terminal);
        try {
            waiter.start("等待审批恢复");
            Map<String, Object> result = chatView.readChatStream(resp, terminal, waiter, true);
            return result != null ? result : Map.of("type", "");
        } finally {
            waiter.stop();
        }
    }

    private void ack(String act, String tool, Terminal terminal) {
        boolean ok = act.startsWith("approve");
        var b = new AttributedStringBuilder();
        b.append("  " + (ok ? "✓ " : act.equals("skip") ? "⏭ " : "✗ ")
            + (ok ? "已批准" : act.equals("skip") ? "已跳过" : "已拒绝") + " · ",
            TuiTheme.fg(ok ? TuiTheme.Role.SUCCESS
                : act.equals("skip") ? TuiTheme.Role.WARNING : TuiTheme.Role.ERROR));
        b.append(tool, TuiTheme.fg(TuiTheme.Role.MUTED));
        terminal.writer().println(b.toAnsi());
    }

    private static String commentOf(String act) {
        return switch (act) {
            case "skip" -> "用户选择跳过";
            case "reject" -> "用户拒绝执行";
            default -> "";
        };
    }

    private void printApprovalCards(List<Map<String, Object>> cards, Terminal terminal) {
        for (int i = 0; i < cards.size(); i++) printApprovalCard(cards.get(i), i + 1, cards.size(), terminal);
    }

    private void printApprovalCard(Map<String, Object> card, int idx, int total, Terminal terminal) {
        var b = new AttributedStringBuilder();
        b.append("  ⏸ 需要批准 " + idx + "/" + total + "：", TuiTheme.fg(TuiTheme.Role.WARNING));
        b.append(TuiJson.str(card, "title"), TuiTheme.bold(TuiTheme.Role.WARNING));
        b.append(TuiMain.DIM + " · " + toolOf(card) + TuiMain.R);
        terminal.writer().println(b.toAnsi());
        String summary = TuiJson.str(card, "summary");
        if (!summary.isBlank()) TuiTerminal.dim(terminal, "    参数: " + summary);
        String reason = TuiJson.str(card, "reason");
        if (!reason.isBlank()) TuiTerminal.dim(terminal, "    原因: " + reason);
        if (alwaysAsk(card)) TuiTerminal.dim(terminal, "    ⚠ 高风险操作：每次都需要确认");
    }

    private void markPending(String sessionId, List<Map<String, Object>> cards, Terminal terminal) {
        if (!cards.isEmpty()) {
            state.setPendingCallId(callOf(cards.get(0)));
            state.setPendingSessionId(sessionId);
        }
        TuiTerminal.dim(terminal, "  审批已挂起：输入 y/a/s/n 快速处理，或 /approvals 重新打开");
    }

    static String callOf(Map<String, Object> card) {
        String id = TuiJson.str(card, "callId");
        return id.isBlank() ? TuiJson.str(card, "toolCallId") : id;
    }

    static String toolOf(Map<String, Object> card) {
        return TuiJson.str(card, "toolName");
    }

    static boolean alwaysAsk(Map<String, Object> card) {
        Object v = card.get("alwaysAsk");
        return Boolean.TRUE.equals(v) || "true".equalsIgnoreCase(String.valueOf(v));
    }

    private String askApproval(String prompt, Terminal terminal) {
        if (reader == null) return "q";
        try {
            String line = reader.readLine(prompt);
            return line == null ? "q" : line.strip();
        } catch (UserInterruptException | EndOfFileException e) {
            return "q";
        }
    }

}
