package com.jujin.harness.analysis;
import com.jujin.harness.market.store.AccountStore;

import com.jujin.harness.analysis.handler.AnalysisAccountHandlers;
import com.jujin.harness.analysis.handler.AnalysisOpsHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 账户与组合域 — 从 {@link AnalysisModule} 拆出的独立装配单元（2026-11-08 基石版）。
 *
 * <p>职责：多账户 CRUD、账户自选、组合状态与成交流水、市场情绪 / 个股脉冲 /
 * 自选总览。语义源头是 {@code AccountStore}（每账号一个 SQLite 文件）。
 *
 * <p>注：{@code POST /api/portfolio/execute} 需要 {@link AnalyseGraph} 产出交易计划，
 * 该路由依赖诊断模块的绑定；两个模块同时安装时由容器解析，无模块间硬依赖。
 */
public final class PortfolioModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(PortfolioService.class).to(PortfolioService.class);

        var routes = b.contribute(Route.class);

        // 账户 CRUD + 自选
        routes.add(Route.get("/api/accounts", AnalysisAccountHandlers.ListAccounts.class));
        routes.add(Route.post("/api/accounts", AnalysisAccountHandlers.CreateAccount.class));
        routes.add(Route.get("/api/accounts/{id}", AnalysisAccountHandlers.GetAccount.class));
        routes.add(Route.put("/api/accounts/{id}", AnalysisAccountHandlers.UpdateAccount.class));
        routes.add(Route.delete("/api/accounts/{id}", AnalysisAccountHandlers.DeleteAccount.class));
        routes.add(Route.get("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlist.class));
        routes.add(Route.post("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlistAdd.class));
        routes.add(Route.delete("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlistRemove.class));

        // 组合状态 / 成交流水（执行路由在诊断模块——需要 AnalyseGraph）
        routes.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));

        // 市场面聚合
        routes.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));
    }
}
