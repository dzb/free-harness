package com.jujin.harness.app.chat;

import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.harness.app.chat.loop.LoopAbility;
import com.jujin.harness.app.chat.loop.LoopProgramExecutor;
import com.jujin.harness.app.chat.loop.LoopService;
import com.jujin.harness.app.chat.loop.LoopTaskStore;
import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramScheduler;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import com.jujin.harness.app.chat.subagent.SubagentAbility;
import com.jujin.harness.app.chat.subagent.SubagentRunner;
import com.jujin.harness.app.chat.subagent.SubagentTaskManager;
import com.jujin.harness.app.goal.GoalAutoService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 对话域装配（审计 2026-11-19 S1：从 AppModule 拆出——此前一个"facade"
 * 同时承载 profile/chat/metrics/SSE/health 五个关注点，路由面与生命周期无法独立）。
 *
 * <p>职责：ChatAgent v2 装配 + {@code /api/chat/*} 路由面 + 会话 Loop 运行时。
 * LLM 缺席由 {@code LlmReadiness} 按请求 503（不在装配层拒绝）。
 */
public final class ChatModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(ChatModule.class);
    /** 会话 Loop 的墙钟 tick 周期。 */
    private static final long LOOP_TICK_SECONDS = 15;

    @Override
    public void bind(Binder binder) {
        // ── Chat Agent v2 (LLM absence is answered 503 per-request via LlmReadiness) ────
        binder.bind(IntentClassifier.class).to(IntentClassifier.class);
        binder.bind(ChatSessionStore.class).to(ChatSessionStore.class);
        binder.bind(com.jujin.harness.app.chat.session.ChatSessionRepository.class)
            .to(c -> c.get(ChatSessionStore.class));
        binder.bind(ChatAgent.class).to(ChatAgent.class);
        binder.bind(SessionConsolidator.class).to(SessionConsolidator.class);
        binder.bind(com.jujin.harness.app.goal.GoalStore.class)
            .to(com.jujin.harness.app.goal.GoalStore.class);
        // ── 目标达成验证（C6）：test/build 预设，无 shell ──────────────────
        binder.bind(com.jujin.harness.app.goal.validate.CommandRunner.class)
            .to(com.jujin.harness.app.goal.validate.ProcessCommandRunner.class);
        binder.bind(com.jujin.harness.app.goal.validate.GoalValidator.class)
            .to(com.jujin.harness.app.goal.validate.CommandGoalValidator.class);
        binder.bind(com.jujin.harness.app.goal.validate.GoalValidationService.class)
            .to(com.jujin.harness.app.goal.validate.GoalValidationService.class);
        // 程序通知收件箱（C7a）：会话级 JSON，随 clearSession 级联。
        binder.bind(com.jujin.harness.app.chat.program.ProgramInboxStore.class)
            .to(com.jujin.harness.app.chat.program.ProgramInboxStore.class);
        binder.bind(com.jujin.harness.app.chat.program.ProgramNoticeSink.class)
            .to(c -> c.get(com.jujin.harness.app.chat.program.ProgramInboxStore.class));
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.tui.TuiCommandAbility.class);
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.goal.GoalAbility.class);

        // ── 会话 Loop（Phase 3）────────────────────────────────────────
        // 构造环：ChatAgent → AbilityRegistry → LoopAbility → LoopService
        //      → LoopProgramExecutor → ChatAgent。执行器把会话归属与 ChatAgent 调用
        //      抽成接缝，ChatAgent 只在真正执行一轮时才解析。
        binder.bind(LoopTaskStore.class).to(LoopTaskStore.class);
        binder.bind(LoopProgramExecutor.class).to(c -> new LoopProgramExecutor(
            sessionId -> {
                var repo = c.get(com.jujin.harness.app.chat.session.ChatSessionRepository.class);
                String user = repo.userIdOf(sessionId);
                return user == null || user.isBlank() ? null
                    : new LoopProgramExecutor.Owner(user, repo.sessionAccount(sessionId));
            },
            (owner, task) -> c.get(ChatAgent.class).chat(owner.userId(), task.prompt(), null,
                task.sessionId(), null, owner.accountId())));
        binder.bind(ProgramExecutor.class).to(c -> c.get(LoopProgramExecutor.class));
        binder.bind(ProgramScheduler.class).to(c ->
            new SessionProgramScheduler(c.get(LoopProgramExecutor.class)));
        binder.bind(LoopService.class).to(LoopService.class);
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(LoopAbility.class);

        // ── 目标自动推进（Phase 5）────────────────────────────────────
        // 独立调度器（自己 new SessionProgramScheduler），不与 LoopService 共用，
        // 否则两边 claimDue 会互相抢任务。
        // ── 只读子代理（Phase 6）────────────────────────────────────
        // ChatAgent → AbilityRegistry → SubagentAbility → SubagentRunner → ChatAgent
        // 是构造环：runner 用容器 provider 延迟取 ChatAgent（只在 task 真正执行时解析）。
        binder.bind(SubagentRunner.class).to(c ->
            (prompt, sessionId, accountId) ->
                c.get(ChatAgent.class).runSubagent(prompt, sessionId, accountId));
        // 异步任务不绑定父 run：runner 走 detached（父取消/轮次结束不影响后台任务）。
        binder.bind(SubagentTaskManager.class).to(c -> new SubagentTaskManager(
            (prompt, sessionId, accountId) -> c.get(ChatAgent.class)
                .runSubagentDetached(prompt, sessionId, accountId),
            c.get(com.jujin.harness.app.chat.program.ProgramInboxStore.class),
            c.get(com.jujin.harness.app.BackgroundExecutor.class)));
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(SubagentAbility.class);

        binder.bind(GoalAutoService.class).to(GoalAutoService.class);
        binder.contribute(RuntimeHook.class).add("goal-auto", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override public void start(Container c) {
                var service = c.get(GoalAutoService.class);
                if (!service.enabled()) {
                    LOG.info("[goal-auto] 已禁用（goal.auto.enabled=false），仅保留策略管理");
                    return;
                }
                service.start();
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "goal-auto-tick");
                    t.setDaemon(true);
                    return t;
                });
                exec.scheduleWithFixedDelay(() -> {
                    try {
                        service.tick(System.currentTimeMillis());
                    } catch (Throwable t) {
                        LOG.warn("[goal-auto] tick 失败: {}", t.getMessage(), t);
                    }
                }, LOOP_TICK_SECONDS, LOOP_TICK_SECONDS, TimeUnit.SECONDS);
                LOG.info("[goal-auto] started ({}s tick)", LOOP_TICK_SECONDS);
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                try {
                    c.get(GoalAutoService.class).stop();
                } catch (RuntimeException e) {
                    LOG.debug("[goal-auto] stop 关闭失败（忽略）: {}", e.getMessage());
                }
            }
        });

        // 15s 墙钟 tick：只领取到期任务并派发虚拟线程；chat.loop.enabled=false 时不启动。
        binder.contribute(RuntimeHook.class).add("chat-loop", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override public void start(Container c) {
                var service = c.get(LoopService.class);
                if (!service.enabled()) {
                    // 关闭时不登记任务、不启动 tick；任务仍可由 loop_* 工具管理
                    LOG.info("[chat-loop] 已禁用（chat.loop.enabled=false），仅保留任务管理");
                    return;
                }
                service.start();
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "chat-loop-tick");
                    t.setDaemon(true);
                    return t;
                });
                exec.scheduleWithFixedDelay(() -> {
                    try {
                        service.tick(System.currentTimeMillis());
                    } catch (Throwable t) {
                        LOG.warn("[chat-loop] tick 失败: {}", t.getMessage(), t);
                    }
                }, LOOP_TICK_SECONDS, LOOP_TICK_SECONDS, TimeUnit.SECONDS);
                LOG.info("[chat-loop] started ({}s tick)", LOOP_TICK_SECONDS);
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                try {
                    c.get(LoopService.class).stop(); // 中断在途 loop 任务，不再派发
                } catch (RuntimeException e) {
                    LOG.debug("[chat-loop] stop 关闭失败（忽略）: {}", e.getMessage());
                }
            }
        });

        // ── Chat endpoints ─────────────────────────────────────
        var routes = binder.contribute(Route.class);
        routes.add(Route.post("/api/chat", com.jujin.harness.app.chat.handler.ChatSendHandlers.SendMessage.class));
        routes.add(Route.get("/api/chat/history", com.jujin.harness.app.chat.handler.ChatHistoryHandlers.GetHistory.class));
        routes.add(Route.get("/api/chat/search", com.jujin.harness.app.chat.handler.ChatHistoryHandlers.SearchMessages.class));
        routes.add(Route.get("/api/chat/stream", com.jujin.harness.app.chat.handler.ChatSendHandlers.ChatStream.class));
        routes.add(Route.post("/api/chat/stream", com.jujin.harness.app.chat.handler.ChatSendHandlers.ChatStreamPost.class));
        routes.add(Route.delete("/api/chat/session", com.jujin.harness.app.chat.handler.ChatSessionHandlers.ClearSession.class));
        // 多会话切换器 — 显式生命周期（getOrCreateSession 的"续聊"语义保持不变）
        routes.add(Route.post("/api/chat/session/new", com.jujin.harness.app.chat.handler.ChatSessionHandlers.NewSession.class));
        routes.add(Route.post("/api/chat/session/switch", com.jujin.harness.app.chat.handler.ChatSessionHandlers.SwitchSession.class));
        routes.add(Route.post("/api/chat/session/truncate", com.jujin.harness.app.chat.handler.ChatSessionHandlers.TruncateSession.class));
        routes.add(Route.post("/api/chat/session/regenerate", com.jujin.harness.app.chat.handler.ChatSessionHandlers.RegenerateSession.class));
        routes.add(Route.post("/api/chat/session/rename", com.jujin.harness.app.chat.handler.ChatSessionHandlers.RenameSession.class));
        // HITL 审批决定 — 恢复挂起的 chat 工具循环
        routes.add(Route.post("/api/chat/hitl/respond", com.jujin.harness.app.chat.handler.ChatApprovalHandlers.RespondHitl.class));
        // 会话运行态 / 停止（P0：会话级单飞，避免两个 chat run 共享 history）
        routes.add(Route.get("/api/chat/status", com.jujin.harness.app.chat.handler.ChatRunHandlers.GetChatStatus.class));
        routes.add(Route.post("/api/chat/stop", com.jujin.harness.app.chat.handler.ChatRunHandlers.StopChat.class));
        routes.add(Route.post("/api/chat/steer", com.jujin.harness.app.chat.handler.ChatRunHandlers.SteerChat.class));
        routes.add(Route.post("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatRunHandlers.QueueChat.class));
        routes.add(Route.get("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatRunHandlers.GetQueue.class));
        routes.add(Route.delete("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatRunHandlers.ClearQueue.class));
        routes.add(Route.get("/api/chat/hitl/pending", com.jujin.harness.app.chat.handler.ChatApprovalHandlers.PendingHitl.class));
        // 会话审批模式（ask/auto/readonly）
        routes.add(Route.get("/api/chat/approval/mode", com.jujin.harness.app.chat.handler.ChatApprovalHandlers.GetApprovalMode.class));
        routes.add(Route.post("/api/chat/approval/mode", com.jujin.harness.app.chat.handler.ChatApprovalHandlers.SetApprovalMode.class));
        // chat 附件 — 上传（存 sessions/attachments/{userId}/），发送时随消息注入
        routes.add(Route.post("/api/chat/attachment", com.jujin.harness.app.chat.handler.ChatAttachmentHandlers.UploadAttachment.class));
        // 深度诊断 SSE 完成后补写最终报告到会话历史
        routes.add(Route.post("/api/chat/diagnosis", com.jujin.harness.app.chat.handler.ChatDiagnosisHandlers.RecordDiagnosis.class));
        // 会话目标 — 用户/前端直接建改查清，不经过 LLM
        routes.add(Route.get("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.GetGoal.class));
        routes.add(Route.post("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.CreateGoal.class));
        routes.add(Route.post("/api/goals/update", com.jujin.harness.app.goal.handler.GoalHandlers.UpdateGoal.class));
        routes.add(Route.delete("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.ClearGoal.class));
        routes.add(Route.get("/api/program/notices",
            com.jujin.harness.app.chat.program.handler.ProgramNoticeHandlers.ListNotices.class));
        routes.add(Route.post("/api/program/notices/read",
            com.jujin.harness.app.chat.program.handler.ProgramNoticeHandlers.MarkRead.class));
        routes.add(Route.delete("/api/program/notices",
            com.jujin.harness.app.chat.program.handler.ProgramNoticeHandlers.Clear.class));
        // 文档知识库 — 片段级 RAG 检索/文本入库/删除（网页由 web_fetch 自动沉淀）
        routes.add(Route.get("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.ListDocuments.class));
        routes.add(Route.get("/api/documents/search", com.jujin.harness.app.document.handler.DocumentHandlers.SearchDocuments.class));
        routes.add(Route.post("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.IngestDocument.class));
        routes.add(Route.delete("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.DeleteDocument.class));
    }
}
