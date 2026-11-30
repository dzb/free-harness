package com.jujin.harness.market.handler;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.service.AlertService;
import com.jujin.harness.market.store.AccountStore;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Map;

/** 账户面路由：自选股 / 价格提醒（universe 采集域与 account_watchlist 语义分离）。 */
public final class WatchlistHandlers {

    private WatchlistHandlers() {}

    public static final class WatchlistGet implements RouteHandler {
        private final AccountStore accounts;
        public WatchlistGet(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = Market.parse(pathVar(ctx, "market"));
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            ctx.sendJson(200, Map.of("market", m.name(), "account", account,
                "stocks", accounts.watchlist(account)));
        }
    }

    public static final class WatchlistSave implements RouteHandler {
        private final AccountStore accounts;
        public WatchlistSave(@Inject AccountStore accounts) { this.accounts = accounts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            Market m = Market.parse(pathVar(ctx, "market"));   // 只支持 CN
            String raw = queryParam(ctx, "stocks");
            if (raw == null) {
                ctx.sendJson(400, Map.of("error", "stocks 参数缺失 — 清空请传 stocks= （空值）")); return;
            }
            // 逐项规范化校验：垃圾代码会被采集/缓存路径原样拼进文件名与上游 URL（审计 2026-09）
            var codes = new LinkedHashSet<String>();
            var rejected = new ArrayList<String>();
            for (String item : raw.split(",")) {
                String t = item.trim();
                if (t.isEmpty()) continue;
                String norm = TickerNormalizer.normalize(t, m);
                if (norm.isEmpty()) rejected.add(t); else codes.add(norm);
            }
            if (!rejected.isEmpty()) {
                ctx.sendJson(400, Map.of("error", "非法代码", "rejected", rejected)); return;
            }
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            accounts.watchlistReplace(account, codes);   // 空集合 = 显式清空该账户自选
            ctx.sendJson(200, Map.of("saved", codes.size(), "account", account));
        }
    }

    public static final class AlertsList implements RouteHandler {
        private final AlertService alerts;
        public AlertsList(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            ctx.sendJson(200, alerts.list(account));
        }
    }

    public static final class AlertsAdd implements RouteHandler {
        private final AlertService alerts;
        public AlertsAdd(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = queryParam(ctx, "code");
            String target = queryParam(ctx, "target");
            String dir = queryParam(ctx, "direction");
            if (code == null || target == null) {
                ctx.sendJson(400, Map.of("error", "code and target required")); return;
            }
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            alerts.add(account, code, code, new BigDecimal(target), dir != null ? dir : "above");
            ctx.sendJson(200, Map.of("added", code, "target", target, "account", account));
        }
    }

    public static final class AlertsRemove implements RouteHandler {
        private final AlertService alerts;
        public AlertsRemove(@Inject AlertService alerts) { this.alerts = alerts; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            // 审计 2026-11-18 P3：code 缺失此前什么都不删却返回 "removed":"all"（语义欺骗）。
            // 显式报错，让调用方知道没删任何东西。
            String code = queryParam(ctx, "code");
            if (code == null || code.isBlank()) {
                ctx.sendJson(400, Map.of("error", "code required"));
                return;
            }
            String account = queryParam(ctx, "account", AccountStore.DEFAULT_ID);
            alerts.remove(account, code);
            ctx.sendJson(200, Map.of("removed", code, "account", account));
        }
    }
}
