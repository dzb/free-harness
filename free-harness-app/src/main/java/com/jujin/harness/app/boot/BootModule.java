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
import com.jujin.harness.app.ops.AdminAuth;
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
        b.bind(LlmSetupService.class).to(LlmSetupService.class);
        b.bind(com.jujin.harness.app.tui.TuiSettingsService.class)
            .to(com.jujin.harness.app.tui.TuiSettingsService.class);
        b.contribute(RuntimeHook.class)
            .addDeferred(SeedWatchlistHook.class)
            .afterIfPresent("data.warmup");
        // 先探就绪（老库：数据已齐但从未点过快采 → 落盘 ready），再调度后台补数
        b.contribute(RuntimeHook.class)
            .addDeferred(ReadyProbeHook.class)
            .afterIfPresent("data.warmup");
        b.contribute(RuntimeHook.class)
            .addDeferred(BackgroundHook.class)
            .afterIfPresent("data.warmup");

        var routes = b.contribute(Route.class);
        routes.add(Route.get("/api/boot/status", Status.class));
        routes.add(Route.post("/api/boot/start", Start.class));
        routes.add(Route.post("/api/boot/defer", Defer.class));
        routes.add(Route.post("/api/boot/skip-stock/{code}", SkipStock.class));
        routes.add(Route.get("/api/setup", SetupApiHandlers.Status.class));
        routes.add(Route.get("/api/setup/models", SetupApiHandlers.Models.class));
        routes.add(Route.post("/api/setup/search", SetupApiHandlers.Search.class));
        // 设置页承接面：GET 读、POST 写（与 /api/setup/search 同一实现与鉴权）
        routes.add(Route.get("/api/settings/web", SetupApiHandlers.WebStatus.class));
        routes.add(Route.post("/api/settings/web", SetupApiHandlers.Search.class));
        routes.add(Route.post("/api/setup/test", SetupApiHandlers.Test.class));
        routes.add(Route.get("/api/setup/providers", SetupApiHandlers.Providers.class));
        routes.add(Route.post("/api/setup/models", SetupApiHandlers.ModelsProbe.class));
        routes.add(Route.get("/api/settings/tui", TuiSettingsGet.class));
        routes.add(Route.post("/api/settings/tui", TuiSettingsSave.class));
        routes.add(Route.get("/api/setup/web-probe", SetupApiHandlers.WebProbe.class));
        routes.add(Route.get("/api/setup/llm", LlmStatus.class));
        routes.add(Route.post("/api/setup/llm", LlmSave.class));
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

    /**
     * 启动探针：调一次 {@link BootstrapService#status()}。
     *
     * <p>老库升级（数据本来就齐、但从未点过「开始准备」）没有 boot.json，若不落盘 ready：
     * 每次启动都会重跑 seed 自选，{@link BackgroundHook} 也永远等不到 ready → 后台全量补数
     * 从不启动。status() 里的「观察即落盘」负责写 ready 并调度后台（幂等）。
     */
    public static final class ReadyProbeHook implements RuntimeHook {
        private final BootstrapService bootstrap;

        @Inject
        public ReadyProbeHook(BootstrapService bootstrap) {
            this.bootstrap = bootstrap;
        }

        @Override public void start(Container c) {
            try {
                bootstrap.status();
            } catch (Exception e) {
                LOG.warn("[boot] ready probe failed: {}", e.getMessage());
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
        private final AdminAuth admin;
        public Start(@Inject BootstrapService bootstrap, @Inject AdminAuth admin) {
            this.bootstrap = bootstrap;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            // 管理写入口（A16）：配了 token 且非 loopback 时要求 Bearer；loopback / 未配 token 放行
            if (!admin.require(ctx)) return;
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

    /**
     * POST /api/boot/defer — 用户跳过准备页（P2-A）：{@code bootstrap.background.delaySeconds}
     * 后仍未就绪则自动快速采集。无 body。
     *
     * <p>鉴权与 {@code /api/boot/start} 同级：两者都挂 {@code AdminAuth.require}——token 未配置
     * 时 no-op、loopback 永远放行，只有「配了 {@code HARNESS_ADMIN_TOKEN} 且非 loopback」才 401。
     * 这三个 boot 写端点（start / defer / skip-stock）属管理写入口（A16），非 loopback 暴露时
     * 不该裸奔；{@code GET /api/boot/status} 是只读，不加。
     */
    public static final class Defer implements RouteHandler {
        private final BootstrapService bootstrap;
        private final AdminAuth admin;
        public Defer(@Inject BootstrapService bootstrap, @Inject AdminAuth admin) {
            this.bootstrap = bootstrap;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            try {
                ctx.sendJson(200, bootstrap.defer());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }

    /** GET /api/setup/llm — 脱敏信息（loopback 或 admin token）。 */
    public static final class LlmStatus implements RouteHandler {
        private final LlmSetupService setup;
        private final AdminAuth admin;

        public LlmStatus(@Inject LlmSetupService setup, @Inject AdminAuth admin) {
            this.setup = setup;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            try {
                ctx.sendJson(200, setup.status());
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }

    /** POST /api/setup/llm — {apiKey, baseUrl?, providerId?, fastModel?, deepModel?}；保存即热生效。 */
    public static final class LlmSave implements RouteHandler {
        private final LlmSetupService setup;
        private final AdminAuth admin;

        public LlmSave(@Inject LlmSetupService setup, @Inject AdminAuth admin) {
            this.setup = setup;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.requireStrict(ctx)) return;   // 敏感写入口：仅 loopback / token
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                String apiKey = body != null ? body.getString("apiKey") : null;
                String baseUrl = body != null ? body.getString("baseUrl") : null;
                String providerId = body != null ? body.getString("providerId") : null;
                String fastModel = body != null ? body.getString("fastModel") : null;
                String deepModel = body != null ? body.getString("deepModel") : null;
                String thinkingModel = body != null ? body.getString("thinkingModel") : null;
                String thinkingMode = body != null ? body.getString("thinkingMode") : null;
                ctx.sendJson(200, setup.save(apiKey, baseUrl, providerId,
                    fastModel, deepModel, thinkingModel, thinkingMode));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }
    }

    /** GET /api/settings/tui — TUI 偏好（当前只有工具轨迹展开开关）。 */
    public static final class TuiSettingsGet implements RouteHandler {
        private final com.jujin.harness.app.tui.TuiSettingsService settings;
        private final AdminAuth admin;

        public TuiSettingsGet(@Inject com.jujin.harness.app.tui.TuiSettingsService settings,
                              @Inject AdminAuth admin) {
            this.settings = settings;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            ctx.sendJson(200, Map.of("traceExpanded", settings.traceExpanded(),
                "activeAccount", settings.activeAccount(), "theme", settings.theme()));
        }
    }

    /** POST /api/settings/tui — {traceExpanded:boolean}；合并写回当前配置文件。 */
    public static final class TuiSettingsSave implements RouteHandler {
        private final com.jujin.harness.app.tui.TuiSettingsService settings;
        private final AdminAuth admin;

        public TuiSettingsSave(@Inject com.jujin.harness.app.tui.TuiSettingsService settings,
                               @Inject AdminAuth admin) {
            this.settings = settings;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.requireStrict(ctx)) return;
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                Boolean expanded = body != null ? body.getBoolean("traceExpanded") : null;
                String account = body != null ? body.getString("activeAccount") : null;
                String theme = body != null ? body.getString("theme") : null;
                if (expanded == null && (account == null || account.isBlank())
                        && (theme == null || theme.isBlank())) {
                    ctx.sendJson(400, Map.of("error", "traceExpanded/activeAccount/theme 至少一个"));
                    return;
                }
                if (expanded != null) settings.setTraceExpanded(expanded);
                if (account != null && !account.isBlank()) settings.setActiveAccount(account.strip());
                if (theme != null && !theme.isBlank()) settings.setTheme(theme.strip());
                ctx.sendJson(200, Map.of("traceExpanded", settings.traceExpanded(),
                    "activeAccount", settings.activeAccount(), "theme", settings.theme(),
                    "applied", true));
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
        private final AdminAuth admin;
        public SkipStock(@Inject BootstrapService bootstrap, @Inject AdminAuth admin) {
            this.bootstrap = bootstrap;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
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
