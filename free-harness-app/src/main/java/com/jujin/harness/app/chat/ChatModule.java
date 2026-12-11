package com.jujin.harness.app.chat;

import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 对话域装配（审计 2026-11-19 S1：从 AppModule 拆出——此前一个"facade"
 * 同时承载 profile/chat/metrics/SSE/health 五个关注点，路由面与生命周期无法独立）。
 *
 * <p>职责：ChatAgent v2 装配 + {@code /api/chat/*} 路由面。
 * LLM 缺席由 {@code LlmReadiness} 按请求 503（不在装配层拒绝）。
 */
public final class ChatModule implements ModuleEx {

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
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.tui.TuiCommandAbility.class);
        binder.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.app.goal.GoalAbility.class);

        // ── Chat endpoints ─────────────────────────────────────
        var routes = binder.contribute(Route.class);
        routes.add(Route.post("/api/chat", com.jujin.harness.app.chat.handler.ChatHandlers.SendMessage.class));
        routes.add(Route.get("/api/chat/history", com.jujin.harness.app.chat.handler.ChatHandlers.GetHistory.class));
        routes.add(Route.get("/api/chat/search", com.jujin.harness.app.chat.handler.ChatHandlers.SearchMessages.class));
        routes.add(Route.get("/api/chat/stream", com.jujin.harness.app.chat.handler.ChatHandlers.ChatStream.class));
        routes.add(Route.post("/api/chat/stream", com.jujin.harness.app.chat.handler.ChatHandlers.ChatStreamPost.class));
        routes.add(Route.delete("/api/chat/session", com.jujin.harness.app.chat.handler.ChatHandlers.ClearSession.class));
        // 多会话切换器 — 显式生命周期（getOrCreateSession 的"续聊"语义保持不变）
        routes.add(Route.post("/api/chat/session/new", com.jujin.harness.app.chat.handler.ChatHandlers.NewSession.class));
        routes.add(Route.post("/api/chat/session/switch", com.jujin.harness.app.chat.handler.ChatHandlers.SwitchSession.class));
        routes.add(Route.post("/api/chat/session/truncate", com.jujin.harness.app.chat.handler.ChatHandlers.TruncateSession.class));
        routes.add(Route.post("/api/chat/session/regenerate", com.jujin.harness.app.chat.handler.ChatHandlers.RegenerateSession.class));
        routes.add(Route.post("/api/chat/session/rename", com.jujin.harness.app.chat.handler.ChatHandlers.RenameSession.class));
        // HITL 审批决定 — 恢复挂起的 chat 工具循环
        routes.add(Route.post("/api/chat/hitl/respond", com.jujin.harness.app.chat.handler.ChatHandlers.RespondHitl.class));
        // 会话运行态 / 停止（P0：会话级单飞，避免两个 chat run 共享 history）
        routes.add(Route.get("/api/chat/status", com.jujin.harness.app.chat.handler.ChatHandlers.GetChatStatus.class));
        routes.add(Route.post("/api/chat/stop", com.jujin.harness.app.chat.handler.ChatHandlers.StopChat.class));
        routes.add(Route.post("/api/chat/steer", com.jujin.harness.app.chat.handler.ChatHandlers.SteerChat.class));
        routes.add(Route.post("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatHandlers.QueueChat.class));
        routes.add(Route.get("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatHandlers.GetQueue.class));
        routes.add(Route.delete("/api/chat/queue", com.jujin.harness.app.chat.handler.ChatHandlers.ClearQueue.class));
        routes.add(Route.get("/api/chat/hitl/pending", com.jujin.harness.app.chat.handler.ChatHandlers.PendingHitl.class));
        // 会话审批模式（ask/auto/readonly）
        routes.add(Route.get("/api/chat/approval/mode", com.jujin.harness.app.chat.handler.ChatHandlers.GetApprovalMode.class));
        routes.add(Route.post("/api/chat/approval/mode", com.jujin.harness.app.chat.handler.ChatHandlers.SetApprovalMode.class));
        // chat 附件 — 上传（存 sessions/attachments/{userId}/），发送时随消息注入
        routes.add(Route.post("/api/chat/attachment", com.jujin.harness.app.chat.handler.ChatHandlers.UploadAttachment.class));
        // 深度诊断 SSE 完成后补写最终报告到会话历史
        routes.add(Route.post("/api/chat/diagnosis", com.jujin.harness.app.chat.handler.ChatHandlers.RecordDiagnosis.class));
        // 会话目标 — 用户/前端直接建改查清，不经过 LLM
        routes.add(Route.get("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.GetGoal.class));
        routes.add(Route.post("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.CreateGoal.class));
        routes.add(Route.post("/api/goals/update", com.jujin.harness.app.goal.handler.GoalHandlers.UpdateGoal.class));
        routes.add(Route.delete("/api/goals", com.jujin.harness.app.goal.handler.GoalHandlers.ClearGoal.class));
        // 文档知识库 — 片段级 RAG 检索/文本入库/删除（网页由 web_fetch 自动沉淀）
        routes.add(Route.get("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.ListDocuments.class));
        routes.add(Route.get("/api/documents/search", com.jujin.harness.app.document.handler.DocumentHandlers.SearchDocuments.class));
        routes.add(Route.post("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.IngestDocument.class));
        routes.add(Route.delete("/api/documents", com.jujin.harness.app.document.handler.DocumentHandlers.DeleteDocument.class));
    }
}
