package com.jujin.freeway.agent.data;

import static com.jujin.freeway.agent.data.DataUtils.intParam;

import com.jujin.freeway.agent.data.db.DataCollector;
import com.jujin.freeway.agent.data.db.KLineRepository;
import com.jujin.freeway.agent.data.screener.MaGoldenCrossScreener;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;

import org.h2.jdbcx.JdbcDataSource;
import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

public final class QuoteModule implements Module2 {

    static final Set<String> WATCHLIST = Set.of(
        "600519", "000858", "688017", "601318", "600036",
        "000333", "002475", "300750", "603259", "600809"
    );

    @Override
    public void bind(Binder b) {
        // ── IoC bindings (used by RuntimeHook) ────────────────
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(DataSource.class).to(c -> h2DataSource());
        b.bind(KLineRepository.class).to(c ->
            new KLineRepository(c.get(DataSource.class)));
        b.bind(DataCollector.class).to(c ->
            new DataCollector(c.get(MootdxClient.class),
                c.get(KLineRepository.class), WATCHLIST,
                c.get(com.jujin.freeway.ioc.EventBus.class)));
        b.bind(MaGoldenCrossScreener.class).to(c ->
            new MaGoldenCrossScreener(new BaiduKLineClient()));

        // ── Local services for route handlers ────────────────
        var svc = new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient());
        var dao = new KLineRepository(h2DataSource());
        var screener = new MaGoldenCrossScreener(new BaiduKLineClient());
        var collector = new DataCollector(new MootdxClient(), dao, WATCHLIST);

        // ── Alert service ───────────────────────────────────
        var alertSvc = new AlertService(
            Path.of(System.getProperty("user.home"), ".freeway-agent"));
        b.bind(AlertService.class).to(c -> alertSvc);

        // ── REST Routes ──────────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/quote/{code}", ctx ->
                ctx.sendJson(200, svc.snapshot(ctx.pathVar("code")))));

        b.contribute(Route.class)
            .add(Route.get("/api/quotes/batch", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                ctx.sendJson(200, svc.snapshotBatch(Arrays.asList(raw.split(","))));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/quote/{code}/kline", ctx -> {
                String code = ctx.pathVar("code");
                int days = intParam(ctx, "days", 60);
                ctx.sendJson(200, dao.query(code,
                    LocalDate.now().minusDays(days), LocalDate.now()));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/screen", ctx -> {
                var quotes = svc.snapshotBatch(new ArrayList<>(WATCHLIST));
                ctx.sendJson(200, screener.screen(new ArrayList<>(quotes.values())));
            }));

        b.contribute(Route.class)
            .add(Route.post("/api/data/collect", ctx -> {
                int count = collector.collectAll();
                ctx.sendJson(200, Map.of("collected", count,
                    "watchlist", collector.watchlist().size()));
            }));

        // ── Price alerts ────────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/alerts", ctx ->
                ctx.sendJson(200, alertSvc.list())));
        b.contribute(Route.class)
            .add(Route.post("/api/alerts", ctx -> {
                String code = ctx.queryParam("code");
                String target = ctx.queryParam("target");
                String dir = ctx.queryParam("direction"); // "above" or "below"
                if (code == null || target == null) {
                    ctx.sendJson(400, Map.of("error", "code and target required")); return;
                }
                alertSvc.add(code, "", new BigDecimal(target), dir != null ? dir : "above");
                ctx.sendJson(200, Map.of("added", code, "target", target));
            }));
        b.contribute(Route.class)
            .add(Route.get("/api/alerts/remove", ctx -> {
                String code = ctx.queryParam("code");
                if (code != null) alertSvc.remove(code);
                ctx.sendJson(200, Map.of("removed", code != null ? code : "all"));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/data/stats", ctx -> {
                ctx.sendJson(200, Map.of("moutaiBars", dao.count("600519"),
                    "dbPath", System.getProperty("user.home") + "/.freeway-agent/stockdb.mv.db"));
            }));

        // ── Runtime: warm up mootdx + collect K-line ─────────
        b.contribute(RuntimeHook.class).add("data.collector", new RuntimeHook() {
            @Override
            public void start(Container c) {
                try {
                    c.get(MootdxClient.class).kline("600519", MootdxClient.Period.DAILY, 1);
                } catch (IOException ignored) {}
                try { c.get(DataCollector.class).collectAll(); } catch (Exception e) {
                    // Logged by DataCollector internally
                }
            }
        });
    }

    public static DataSource h2DataSource() {
        Path dbDir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        try { java.nio.file.Files.createDirectories(dbDir); } catch (IOException ignored) {}
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:file:" + dbDir.resolve("stockdb").toAbsolutePath()
            + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        ds.setUser("sa"); ds.setPassword("");
        return ds;
    }
}
