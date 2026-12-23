package com.jujin.harness.app.portfolio;
import com.jujin.harness.market.store.AccountStore;

import com.jujin.harness.app.portfolio.handler.AccountHandlers;
import com.jujin.harness.app.portfolio.handler.PortfolioHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 账户与组合域 — 从 {@link DiagnosisModule} 拆出的独立装配单元（2026-11-08 基石版）。
 *
 * <p>职责：多账户 CRUD、账户自选、组合状态与成交流水、市场情绪 / 个股脉冲 /
 * 自选总览。语义源头是 {@code AccountStore}（每账号一个 SQLite 文件）。
 *
 * <p>注：{@code POST /api/portfolio/execute} 需要 {@link DiagnosisGraph} 产出交易计划，
 * 该路由依赖诊断模块的绑定；两个模块同时安装时由容器解析，无模块间硬依赖。
 */
public final class PortfolioModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.bind(AccountTradingService.class).to(AccountTradingService.class);
        // BatchScoreEngine lives in BacktestModule; minimum app subsets may omit it.
        // Then the endpoint explicitly reports unscored holdings instead of failing startup.
        b.bind(PortfolioFactorAttributionService.class).to(c -> {
            com.jujin.harness.strategy.BatchScoreEngine scorer = null;
            try { scorer = c.get(com.jujin.harness.strategy.BatchScoreEngine.class); }
            catch (RuntimeException missingScorer) { /* handled as no-scored-holdings below */ }
            return new PortfolioFactorAttributionService(c.get(AccountTradingService.class),
                c.get(com.jujin.harness.market.store.AccountStore.class), scorer);
        });

        var routes = b.contribute(Route.class);

        // 账户 CRUD + 自选
        routes.add(Route.get("/api/accounts", AccountHandlers.ListAccounts.class));
        routes.add(Route.post("/api/accounts", AccountHandlers.CreateAccount.class));
        routes.add(Route.get("/api/accounts/{id}", AccountHandlers.GetAccount.class));
        routes.add(Route.put("/api/accounts/{id}", AccountHandlers.UpdateAccount.class));
        routes.add(Route.delete("/api/accounts/{id}", AccountHandlers.DeleteAccount.class));

        // 组合状态 / 成交流水（execute 需 DiagnosisGraph 产交易计划，依赖诊断模块绑定，容器解析）
        routes.add(Route.get("/api/portfolio", PortfolioHandlers.PortfolioState.class));
        routes.add(Route.get("/api/portfolio/factor-exposure", PortfolioHandlers.PortfolioFactorExposure.class));
        routes.add(Route.post("/api/portfolio/execute", PortfolioHandlers.PortfolioExecute.class));

        // 市场面聚合
        routes.add(Route.get("/api/sentiment/{market}", PortfolioHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", PortfolioHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", PortfolioHandlers.WatchlistOverview.class));
    }
}
