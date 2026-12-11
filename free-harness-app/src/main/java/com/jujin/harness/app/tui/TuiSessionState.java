package com.jujin.harness.app.tui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TUI 会话/运行/状态栏状态（B5a 从 TuiMain 外移）。
 *
 * <p>只搬非渲染状态：会话/账户、待发附件、审批挂起、工具轨迹计数、状态栏快照与
 * 诊断事件游标。deltaBuf/tableBuf/inCodeBlock 等渲染缓冲仍在 TuiMain（B5c）。
 *
 * <p>线程可见性保持原语义：状态栏相关字段 {@code volatile}（后台 poller 写、命令线程读）；
 * 集合 getter 返回活引用（与原字段用法一致，TUI 单线程访问）。
 */
public final class TuiSessionState {

    // 多会话：当前活动会话（空 = 未建，首条消息服务端自建）/ 当前账户
    private String activeSessionId = "";
    private String activeAccountId = "default";

    /** 待发附件（/attach 上传后的 id+名），随下一条消息发出后清空。 */
    private final List<Map<String, String>> pendingAttachments = new ArrayList<>();

    // HITL 挂起态
    private String pendingCallId;
    private String pendingSessionId;
    /** 本次 submitDecision 的最终 result 是否已由 SSE 渲染。 */
    private boolean decisionStreamRendered;

    /** 工具调用是否实时展开（默认折叠；/trace on|off 切换）。 */
    private boolean traceExpanded;
    private int toolCount;
    /** 上一轮工具轨迹（折叠时 RESULT 只打摘要，/trace 展开详情）。 */
    private final List<String> lastToolTrace = new ArrayList<>();
    private int turnToolCount;
    private final LinkedHashMap<String, Integer> turnToolCounts = new LinkedHashMap<>();
    /**
     * 审批挂起前已发生的工具调用。续跑 SSE 是同一轮的第二段流，计数必须接着上一段，
     * 否则摘要只剩审批后的调用；同时在 APPROVAL_REQUEST 时不能先打一次摘要。
     */
    private int deferredToolCount;
    private final LinkedHashMap<String, Integer> deferredToolCounts = new LinkedHashMap<>();

    // 状态行快照：后台 poller 更新，printStatusBar 只读缓存
    private volatile TuiStatusLine.Snapshot statusSnapshot;
    private volatile long statusFetchedAt;
    private volatile String statusSession;
    private volatile String statusAccount;
    private volatile boolean statusPollerRunning;
    private volatile Thread statusPoller;

    /** 诊断完成事件游标（/api/diagnosis/events?after=）。 */
    private long diagnosisEventCursor = 0;

    public String activeSessionId() { return activeSessionId; }
    public void setActiveSessionId(String sessionId) { this.activeSessionId = sessionId; }

    public String activeAccountId() { return activeAccountId; }
    public void setActiveAccountId(String accountId) { this.activeAccountId = accountId; }

    /** 活引用：调用方沿用 add/clear/size 等原字段用法。 */
    public List<Map<String, String>> pendingAttachments() { return pendingAttachments; }

    public String pendingCallId() { return pendingCallId; }
    public void setPendingCallId(String callId) { this.pendingCallId = callId; }

    public String pendingSessionId() { return pendingSessionId; }
    public void setPendingSessionId(String sessionId) { this.pendingSessionId = sessionId; }

    public boolean decisionStreamRendered() { return decisionStreamRendered; }
    public void setDecisionStreamRendered(boolean rendered) { this.decisionStreamRendered = rendered; }

    public boolean traceExpanded() { return traceExpanded; }
    public void setTraceExpanded(boolean expanded) { this.traceExpanded = expanded; }

    public int toolCount() { return toolCount; }
    public void setToolCount(int count) { this.toolCount = count; }
    public void addToolCount(int delta) { this.toolCount += delta; }

    /** 活引用（add/remove/set/clear 原用法）。 */
    public List<String> lastToolTrace() { return lastToolTrace; }

    public int turnToolCount() { return turnToolCount; }
    public void setTurnToolCount(int count) { this.turnToolCount = count; }
    public void addTurnToolCount(int delta) { this.turnToolCount += delta; }

    /** 活引用（clear/putAll/merge 原用法）。 */
    public LinkedHashMap<String, Integer> turnToolCounts() { return turnToolCounts; }

    public int deferredToolCount() { return deferredToolCount; }
    public void setDeferredToolCount(int count) { this.deferredToolCount = count; }

    public LinkedHashMap<String, Integer> deferredToolCounts() { return deferredToolCounts; }

    public TuiStatusLine.Snapshot statusSnapshot() { return statusSnapshot; }
    public void setStatusSnapshot(TuiStatusLine.Snapshot snapshot) { this.statusSnapshot = snapshot; }

    public long statusFetchedAt() { return statusFetchedAt; }
    public void setStatusFetchedAt(long fetchedAt) { this.statusFetchedAt = fetchedAt; }

    public String statusSession() { return statusSession; }
    public void setStatusSession(String session) { this.statusSession = session; }

    public String statusAccount() { return statusAccount; }
    public void setStatusAccount(String account) { this.statusAccount = account; }

    public boolean statusPollerRunning() { return statusPollerRunning; }
    public void setStatusPollerRunning(boolean running) { this.statusPollerRunning = running; }

    public Thread statusPoller() { return statusPoller; }
    public void setStatusPoller(Thread poller) { this.statusPoller = poller; }

    public long diagnosisEventCursor() { return diagnosisEventCursor; }
    public void setDiagnosisEventCursor(long cursor) { this.diagnosisEventCursor = cursor; }
}
