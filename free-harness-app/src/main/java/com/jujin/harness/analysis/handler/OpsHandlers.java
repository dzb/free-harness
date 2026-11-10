package com.jujin.harness.analysis.handler;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.analysis.BacktestJobService;
import com.jujin.harness.analysis.BatchDiagnosisService;
import com.jujin.harness.analysis.WeightCalibrationService;
import com.jujin.harness.backtest.BacktestConfig;
import com.jujin.harness.backtest.BacktestEngine;
import com.jujin.harness.backtest.BacktestGuard;
import com.jujin.harness.backtest.BacktestSerializer;
import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.backtest.StrategyPluginRegistry;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.persona.Analyst;
import com.jujin.harness.diagnosis.persona.AnalystFundamentals;
import com.jujin.harness.diagnosis.persona.AnalystHotMoney;
import com.jujin.harness.diagnosis.persona.AnalystLockup;
import com.jujin.harness.diagnosis.persona.AnalystMarket;
import com.jujin.harness.diagnosis.persona.AnalystNews;
import com.jujin.harness.diagnosis.persona.AnalystPolicy;
import com.jujin.harness.diagnosis.persona.AnalystSentiment;
import com.jujin.harness.diagnosis.persona.AssumptionExtractor;
import com.jujin.harness.diagnosis.persona.CatalystHunter;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.strategy.RecommendationService;
import com.jujin.harness.strategy.StrategyDef;
import com.jujin.harness.strategy.momentum.MomentumStrategy;
import com.jujin.harness.strategy.runtime.KlineMarketDataAccess;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.jujin.harness.market.DataUtils.errorMessage;
import static com.jujin.harness.market.DataUtils.intParam;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * 运维路由（datapack 导入导出 / 数据面 health，OpsModule）。
 */
public final class OpsHandlers {

    private OpsHandlers() {}

    /** POST /api/admin/export-datapack — 导出公共数据 zip。 */
    public static final class DataPackExport implements RouteHandler {
        private final com.jujin.harness.analysis.DataPackService svc;
        public DataPackExport(@Inject com.jujin.harness.analysis.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try {
                var pack = svc.export();
                ctx.sendJson(200, Map.of("exported", true, "path", pack.toString(),
                    "sizeBytes", java.nio.file.Files.size(pack)));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }


    /** POST /api/admin/import-datapack — 导入 data-pack zip（body: {path: "..."}）。 */
    public static final class DataPackImport implements RouteHandler {
        private final com.jujin.harness.analysis.DataPackService svc;
        public DataPackImport(@Inject com.jujin.harness.analysis.DataPackService svc) { this.svc = svc; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var body = com.jujin.freeway.commons.json.JsonUtils.parseObject(ctx.bodyText());
            String path = body != null ? body.getString("path") : null;
            if (path == null || path.isBlank()) {
                ctx.sendJson(400, Map.of("error", "path required")); return;
            }
            try {
                var backup = svc.importPack(java.nio.file.Path.of(path));
                ctx.sendJson(200, Map.of("imported", true, "backupDir", backup.toString()));
            } catch (IllegalArgumentException | SecurityException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", errorMessage(e)));
            }
        }
    }


    public static final class DataFeedInfo implements RouteHandler {
        private final DataFeed dataFeed;
        private final LlmReadiness llm;
        public DataFeedInfo(@Inject DataFeed dataFeed, @Inject LlmReadiness llm) { this.llm = llm; this.dataFeed = dataFeed; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            if ("adapters".equals(queryParam(ctx, "detail"))) {
                ctx.sendJson(200, dataFeed.adapterHealth());
                return;
            }
            var health = dataFeed.healthCheck();
            var info = new LinkedHashMap<String, Object>();
            info.put("markets", List.of("CN"));
            info.put("adapterCount", health.size());
            info.put("topics", health);
            ctx.sendJson(200, info);
        }
    }
}
