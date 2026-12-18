package com.jujin.harness.app.portfolio.handler;
import static com.jujin.harness.market.DataUtils.pathVar;

import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;


/**
 * 账户 CRUD 路由。账户绑定 investStyle（诊断风格与 TaskContract 约束的来源）；
 * 自选与持仓经账户隔离。资金安全：有持仓的账户拒绝删除。
 */
public final class AccountHandlers {

    private AccountHandlers() {}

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
        private final AdminAuth auth;
        public ListAccounts(@Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            ctx.sendJson(200, Map.of("accounts", accounts.accounts().stream()
                .map(AccountHandlers::view).toList()));
        }
    }

    public static final class GetAccount implements RouteHandler {
        private final AccountStore accounts;
        private final AdminAuth auth;
        public GetAccount(@Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = pathVar(ctx, "id");
            if (id == null || !id.equals(id.strip())) {
                ctx.sendJson(404, Map.of("error", "account not found")); return;
            }
            var a = accounts.account(id);
            if (a == null) ctx.sendJson(404, Map.of("error", "account not found"));
            else ctx.sendJson(200, view(a));
        }
    }

    public static final class CreateAccount implements RouteHandler {
        private final AccountStore accounts;
        private final AdminAuth auth;
        public CreateAccount(@Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            com.jujin.freeway.commons.json.JsonObject body;
            try {
                body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            } catch (RuntimeException e) {
                ctx.sendJson(400, Map.of("error", "JSON body 非法")); return;
            }
            if (body == null) { ctx.sendJson(400, Map.of("error", "JSON body required")); return; }
            String name = body.getString("name");
            if (name == null || name.isBlank()) {
                ctx.sendJson(400, Map.of("error", "name required")); return;
            }
            String style = body.getString("investStyle");
            if (style != null && !style.isBlank() && !validStyle(style)) {
                ctx.sendJson(400, Map.of("error", "未知 investStyle: " + style)); return;
            }
            BigDecimal cash = null;
            Object rawCash = body.get("initialCash");
            if (rawCash != null) {
                try {
                    cash = rawCash instanceof Number n ? new BigDecimal(n.toString())
                        : new BigDecimal(String.valueOf(rawCash).strip());
                } catch (RuntimeException e) {
                    ctx.sendJson(400, Map.of("error", "initialCash 必须为数字")); return;
                }
            }
            try {
                var a = accounts.createAccount(name.strip(), style, cash);
                ctx.sendJson(200, view(a));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }

    public static final class UpdateAccount implements RouteHandler {
        private final AccountStore accounts;
        private final AdminAuth auth;
        public UpdateAccount(@Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = pathVar(ctx, "id");
            if (id == null || !id.equals(id.strip()) || accounts.account(id) == null) {
                ctx.sendJson(404, Map.of("error", "account not found")); return;
            }
            com.jujin.freeway.commons.json.JsonObject body;
            try {
                body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            } catch (RuntimeException e) {
                ctx.sendJson(400, Map.of("error", "JSON body 非法")); return;
            }
            String name = body != null ? body.getString("name") : null;
            String style = body != null ? body.getString("investStyle") : null;
            if (name != null && (name.isBlank() || name.strip().length() > 80)) {
                ctx.sendJson(400, Map.of("error", "name 长度需在 1-80")); return;
            }
            if (style != null && !style.isBlank() && !validStyle(style)) {
                ctx.sendJson(400, Map.of("error", "未知 investStyle: " + style)); return;
            }
            try {
                accounts.updateAccount(id, name, style);
                ctx.sendJson(200, view(accounts.account(id)));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            }
        }
    }

    public static final class DeleteAccount implements RouteHandler {
        private final AccountStore accounts;
        private final AdminAuth auth;
        public DeleteAccount(@Inject AccountStore accounts, @Inject AdminAuth auth) {
            this.accounts = accounts; this.auth = auth;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!auth.requireStrict(ctx)) return;
            String id = pathVar(ctx, "id");
            if (id == null || !id.equals(id.strip()) || accounts.account(id) == null) {
                ctx.sendJson(404, Map.of("error", "account not found")); return;
            }
            try {
                accounts.deleteAccount(id);
                ctx.sendJson(200, Map.of("deleted", id));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(404, Map.of("error", "account not found"));
            } catch (IllegalStateException e) {
                boolean inUse = e.getMessage() != null && e.getMessage().contains("still holds");
                ctx.sendJson(inUse ? 409 : 500, Map.of("error", e.getMessage()));
            }
        }
    }

    private static boolean validStyle(String raw) {
        String s = raw == null ? "" : raw.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (s) {
            case "momentum", "trend", "value", "valuecontrarian", "garp", "growth",
                 "quant", "quantitative" -> true;
            default -> false;
        };
    }
}
