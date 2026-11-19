package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AccountStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 首启引导装配（docs/first-run.md）：三个 /api/boot/* 端点 + 预置自选 seed。
 *
 * <p>seed 挂 {@code data.warmup} 之后（股票索引已加载）；{@code boot.json} 已存在
 * 时不再 seed——用户已经进过首启流程，清空自选是明确意图，不重灌。
 */
public final class BootModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(BootModule.class);

    @Override
    public void bind(Binder b) {
        b.bind(BootstrapService.class).to(BootstrapService.class);
        b.bind(BackgroundBackfillService.class).to(BackgroundBackfillService.class);
        b.contribute(RuntimeHook.class)
            .addDeferred(SeedWatchlistHook.class)
            .afterIfPresent("data.warmup");
        b.contribute(RuntimeHook.class)
            .addDeferred(BackgroundHook.class)
            .afterIfPresent("data.warmup");

        var routes = b.contribute(Route.class);
        routes.add(Route.get("/api/boot/status", Status.class));
        routes.add(Route.post("/api/boot/start", Start.class));
        routes.add(Route.post("/api/boot/skip-stock/{code}", SkipStock.class));
    }

    /** 首次启动：default 账户自选为空且从未进过首启流程 → seed 预置 10 只。 */
    public static final class SeedWatchlistHook implements RuntimeHook {
        private final AccountStore accounts;
        private final StockInfoIndex index;
        private final SymbolSource symbols;

        @Inject
        public SeedWatchlistHook(AccountStore accounts, StockInfoIndex index, SymbolSource symbols) {
            this.accounts = accounts;
            this.index = index;
            this.symbols = symbols;
        }

        @Override public void start(Container c) {
            try {
                if (Files.exists(BootstrapService.defaultStateFile())) return;
                if (accounts == null || !accounts.watchlist(AccountStore.DEFAULT_ID).isEmpty()) return;
                var known = index != null ? new HashSet<>(index.allCnCodes()) : new HashSet<String>();
                String override = symbols != null
                    ? symbols.resolve(DefaultWatchlist.CONFIG_KEY, null) : null;
                var codes = DefaultWatchlist.resolve(override, known);
                if (codes.isEmpty()) {
                    LOG.warn("[boot] seed skipped — stock index empty or no valid default codes");
                    return;
                }
                accounts.watchlistAdd(AccountStore.DEFAULT_ID, codes);
                LOG.info("[boot] seeded {} default watchlist codes for first run", codes.size());
            } catch (Exception e) {
                LOG.warn("[boot] seed watchlist failed: {}", e.getMessage());
            }
        }

        @Override public void stop(Container c) { }
    }

    /** 返回用户/重启续跑：首启已完成（boot.json stage=ready）才调度后台全量补数。 */
    public static final class BackgroundHook implements RuntimeHook {
        private final BackgroundBackfillService background;

        @Inject
        public BackgroundHook(BackgroundBackfillService background) {
            this.background = background;
        }

        @Override public void start(Container c) {
            try {
                BootState state = BootState.load(BootstrapService.defaultStateFile());
                if (!"ready".equals(state.stage)) return;
                background.schedule();
            } catch (Exception e) {
                LOG.warn("[boot] background schedule failed: {}", e.getMessage());
            }
        }

        @Override public void stop(Container c) { }
    }

    /** GET /api/boot/status — 聚合状态（阶段 / 逐股 / 门禁 / 回填进度）。 */
    public static final class Status implements RouteHandler {
        private final BootstrapService bootstrap;
        public Status(@Inject BootstrapService bootstrap) { this.bootstrap = bootstrap; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                ctx.sendJson(200, bootstrap.status());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }

    /** POST /api/boot/start — body 可传 {codes:[...], sinceYears:N}；空 = 用现有自选。 */
    public static final class Start implements RouteHandler {
        private final BootstrapService bootstrap;
        public Start(@Inject BootstrapService bootstrap) { this.bootstrap = bootstrap; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                List<String> codes = null;
                Integer sinceYears = null;
                String body = ctx.bodyText();
                if (body != null && !body.isBlank()) {
                    var obj = JsonUtils.parseObject(body);
                    if (obj != null) {
                        var arr = obj.getArray("codes");
                        if (arr != null && !arr.isEmpty()) {
                            codes = new ArrayList<>();
                            for (int i = 0; i < arr.size(); i++) {
                                String code = arr.getString(i);
                                if (code != null && !code.isBlank()) codes.add(code);
                            }
                        }
                        sinceYears = obj.getInt("sinceYears");
                    }
                }
                ctx.sendJson(200, bootstrap.start(codes, sinceYears));
            } catch (BootstrapService.BusyException e) {
                ctx.sendJson(409, Map.of("error", e.getMessage()));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }

    /** POST /api/boot/skip-stock/{code} — 采不到数据的自选标记降级，不阻塞进入。 */
    public static final class SkipStock implements RouteHandler {
        private final BootstrapService bootstrap;
        public SkipStock(@Inject BootstrapService bootstrap) { this.bootstrap = bootstrap; }

        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                String code = DataUtils.pathVar(ctx, "code");
                ctx.sendJson(200, bootstrap.skipStock(code));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }
}
