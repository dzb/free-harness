package com.jujin.harness.analysis.handler;

import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.harness.market.DataUtils.pathVar;

/**
 * 账户 CRUD 路由。账户绑定 investStyle（诊断风格与 TaskContract 约束的来源）；
 * 自选与持仓经账户隔离。资金安全：有持仓的账户拒绝删除。
 */
public final class AnalysisAccountHandlers {

    private AnalysisAccountHandlers() {}

    private static Map<String, Object> view(AccountStore.Account a) {
        var m = new LinkedHashMap<String, Object>();
        m.put("id", a.id());
        m.put("name", a.name());
        m.put("investStyle", a.investStyle());
        m.put("cash", a.cash().toPlainString());
        m.put("initialCash", a.initialCash().toPlainString());
        m.put("createdAt", a.createdAt());
        return m;
    }

    public static final class ListAccounts implements RouteHandler {
        private final AccountStore accounts;
        public ListAccounts(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of("accounts", accounts.accounts().stream()
                .map(AnalysisAccountHandlers::view).toList()));
        }
    }

    public static final class GetAccount implements RouteHandler {
        private final AccountStore accounts;
        public GetAccount(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var a = accounts.account(decode(pathVar(ctx, "id")));
            if (a == null) ctx.sendJson(404, Map.of("error", "account not found"));
            else ctx.sendJson(200, view(a));
        }
    }

    public static final class CreateAccount implements RouteHandler {
        private final AccountStore accounts;
        private final LlmReadiness llm;
        public CreateAccount(@Inject AccountStore accounts, @Inject LlmReadiness llm) {
            this.accounts = accounts; this.llm = llm;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            // 账户管理不依赖 LLM，但保持与同组路由一致的就绪门槛语义
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String name = body != null ? body.getString("name") : null;
            if (name == null || name.isBlank()) {
                ctx.sendJson(400, Map.of("error", "name required")); return;
            }
            String style = body.getString("investStyle");
            BigDecimal cash = body.getString("initialCash") != null
                ? new BigDecimal(body.getString("initialCash")) : null;
            var a = accounts.createAccount(name.strip(), style, cash);
            ctx.sendJson(200, view(a));
        }
    }

    public static final class UpdateAccount implements RouteHandler {
        private final AccountStore accounts;
        public UpdateAccount(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = decode(pathVar(ctx, "id"));
            if (accounts.account(id) == null) {
                ctx.sendJson(404, Map.of("error", "account not found")); return;
            }
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            accounts.updateAccount(id,
                body != null ? body.getString("name") : null,
                body != null ? body.getString("investStyle") : null);
            ctx.sendJson(200, view(accounts.account(id)));
        }
    }

    public static final class DeleteAccount implements RouteHandler {
        private final AccountStore accounts;
        public DeleteAccount(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = decode(pathVar(ctx, "id"));
            try {
                accounts.deleteAccount(id);
                ctx.sendJson(200, Map.of("deleted", id));
            } catch (IllegalStateException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage()));
            }
        }
    }

    // ── 账户自选 ────────────────────────────────────────────

    public static final class AccountWatchlist implements RouteHandler {
        private final AccountStore accounts;
        public AccountWatchlist(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = decode(pathVar(ctx, "id"));
            ctx.sendJson(200, Map.of("account", id, "stocks", accounts.watchlist(id)));
        }
    }

    public static final class AccountWatchlistAdd implements RouteHandler {
        private final AccountStore accounts;
        public AccountWatchlistAdd(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = decode(pathVar(ctx, "id"));
            String raw = com.jujin.harness.market.DataUtils.queryParam(ctx, "stocks");
            if (raw == null) { ctx.sendJson(400, Map.of("error", "stocks required")); return; }
            var codes = new java.util.LinkedHashSet<String>();
            var rejected = new java.util.ArrayList<String>();
            for (String item : raw.split(",")) {
                String t = item.trim();
                if (t.isEmpty()) continue;
                String norm = com.jujin.harness.market.TickerNormalizer.normalize(t, Market.CN);
                if (norm.isEmpty()) rejected.add(t); else codes.add(norm);
            }
            if (!rejected.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "非法代码", "rejected", rejected)); return;
            }
            accounts.watchlistAdd(id, codes);
            ctx.sendJson(200, Map.of("account", id, "added", codes.size()));
        }
    }

    public static final class AccountWatchlistRemove implements RouteHandler {
        private final AccountStore accounts;
        public AccountWatchlistRemove(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String id = decode(pathVar(ctx, "id"));
            String raw = com.jujin.harness.market.DataUtils.queryParam(ctx, "stocks");
            if (raw == null) { ctx.sendJson(400, Map.of("error", "stocks required")); return; }
            var codes = new java.util.LinkedHashSet<String>();
            for (String item : raw.split(",")) {
                String t = item.trim();
                if (!t.isEmpty()) codes.add(t);
            }
            accounts.watchlistRemove(id, codes);
            ctx.sendJson(200, Map.of("account", id, "removed", codes.size()));
        }
    }
}
