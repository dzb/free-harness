package com.jujin.freeway.agent.data;

import com.jujin.freeway.agent.data.db.DataCollector;
import com.jujin.freeway.agent.data.db.KLineRepository;
import com.jujin.freeway.agent.data.screener.MaGoldenCrossScreener;
import com.jujin.freeway.agent.data.screener.ScoringSignal;
import com.jujin.freeway.agent.data.screener.StockScreener;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;

import org.h2.jdbcx.JdbcDataSource;
import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;

public final class QuoteModule implements Module2 {

    private static final Set<String> DEFAULT_WATCHLIST = Set.of(
        "600519", "000858", "688017", "601318", "600036",
        "000333", "002475", "300750", "603259", "600809"
    );

    @Override
    public void bind(Binder b) {
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);
        b.bind(QuoteService.class).to(QuoteServiceImpl.class);

        // ── Database ────────────────────────────────────────────
        b.bind(DataSource.class).to(c -> h2DataSource());
        b.bind(KLineRepository.class).to(c ->
            new KLineRepository(c.get(DataSource.class)));

        // ── Data collector ──────────────────────────────────────
        b.bind(DataCollector.class).to(c ->
            new DataCollector(c.get(MootdxClient.class),
                c.get(KLineRepository.class), DEFAULT_WATCHLIST));

        // ── Screeners ───────────────────────────────────────────
        b.bind(MaGoldenCrossScreener.class).to(c ->
            new MaGoldenCrossScreener(c.get(BaiduKLineClient.class)));

        // ── Capture services for route handlers ─────────────────
        var svc = new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient());
        var dao = new KLineRepository(h2DataSource());
        var moc = new MaGoldenCrossScreener(new BaiduKLineClient());
        var collector = new DataCollector(new MootdxClient(), dao, DEFAULT_WATCHLIST);

        // ── REST: Quoting ───────────────────────────────────────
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
            .add(Route.get("/api/quote/:code/kline", ctx -> {
                String code = ctx.pathVar("code");
                int days = intParam(ctx, "days", 60);
                ctx.sendJson(200, dao.query(code,
                    LocalDate.now().minusDays(days), LocalDate.now()));
            }));

        // ── REST: Screening ─────────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/screen", ctx -> {
                var quotes = svc.snapshotBatch(new ArrayList<>(DEFAULT_WATCHLIST));
                var signals = moc.screen(new ArrayList<>(quotes.values()));
                ctx.sendJson(200, signals);
            }));

        // ── REST: Data collection ───────────────────────────────
        b.contribute(Route.class)
            .add(Route.post("/api/data/collect", ctx -> {
                int count = collector.collectAll();
                ctx.sendJson(200, Map.of("collected", count,
                    "watchlist", collector.watchlist().size()));
            }));

        // ── REST: DB stats ──────────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/data/stats", ctx -> {
                ctx.sendJson(200, Map.of("moutaiBars", dao.count("600519"),
                    "dbPath", System.getProperty("user.home") + "/.freeway-agent/stockdb.mv.db"));
            }));

        // ── Runtime ─────────────────────────────────────────────
        b.contribute(RuntimeHook.class).add("data.collector", new RuntimeHook() {
            @Override
            public void start(Container c) {
                try {
                    c.get(MootdxClient.class).kline("600519", MootdxClient.Period.DAILY, 1);
                } catch (IOException ignored) {}
                try { c.get(DataCollector.class).collectAll(); } catch (Exception e) {
                    e.printStackTrace();
                }
            }
        });
    }

    private static DataSource h2DataSource() {
        Path dbDir = Path.of(System.getProperty("user.home"), ".freeway-agent");
        try { java.nio.file.Files.createDirectories(dbDir); } catch (IOException ignored) {}
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:file:" + dbDir.resolve("stockdb").toAbsolutePath()
            + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }
}
