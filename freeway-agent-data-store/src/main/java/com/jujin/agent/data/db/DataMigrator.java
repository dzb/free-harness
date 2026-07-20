package com.jujin.agent.data.db;

import com.jujin.agent.data.FundamentalsClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 数据迁移器 — 将 JSONL 缓存数据写入 SQLite，后续新数据双写。
 *
 * <p>一次性迁移完成后，新的基本面数据通过 double-write 同时写入 JSONL（向后兼容）和 SQLite。
 */
public final class DataMigrator {

    private static final Logger LOG = LoggerFactory.getLogger(DataMigrator.class);

    private final FinDataStore db;
    private final FundamentalsCache jsonlCache;
    private final KlineStore klineStore;

    @Inject
    public DataMigrator(FinDataStore db, FundamentalsCache jsonlCache, KlineStore klineStore) {
        this.db = db;
        this.jsonlCache = jsonlCache;
        this.klineStore = klineStore;
    }

    /** 从 JSONL 迁移所有股票基本面数据到 SQLite。 */
    public int migrateFundamentals() {
        LOG.info("Starting fundamentals migration from JSONL to SQLite...");
        int total = 0;
        var codes = listStockCodes();
        int batchSize = 100;
        var batch = new ArrayList<FinDataStore.FundRow>(batchSize);

        for (String code : codes) {
            try {
                var lines = jsonlCache.queryHistory(code, LocalDate.now(), 90, 40);
                for (String line : lines) {
                    var row = parseFundRow(code, line);
                    if (row != null) batch.add(row);
                }
                if (batch.size() >= batchSize) {
                    total += db.upsertFundamentals(batch);
                    batch.clear();
                }
            } catch (Exception e) {
                LOG.warn("Migration failed for {}: {}", code, e.getMessage());
            }
        }
        if (!batch.isEmpty()) total += db.upsertFundamentals(batch);
        LOG.info("Fundamentals migration complete: {} rows written", total);
        return total;
    }

    /** 从 TickFlow 或东财拉取最新基本面并写入 SQLite（替代 JSONL append）。 */
    public int refreshFundamentals(FundamentalsClient client, String code) {
        try {
            var indicators = client.fetch(StockIdentity.of(code, Market.CN));
            if (indicators.isEmpty()) return 0;
            var rows = new ArrayList<FinDataStore.FundRow>(indicators.size());
            for (var ind : indicators) {
                rows.add(new FinDataStore.FundRow(
                    code, "CN",
                    ind.reportDate() != null ? ind.reportDate().substring(0, 10) : "",
                    ind.revenue(), ind.netProfit(), ind.roe(), ind.eps(), ind.bps(),
                    ind.grossMargin(),
                    // netMargin: 如果API返回0用np/rev推算
                    (ind.netMargin() != null && ind.netMargin() != 0) ? ind.netMargin()
                        : (ind.revenue() != null && ind.revenue() > 0 && ind.netProfit() != null
                            ? ind.netProfit() / ind.revenue() * 100 : null),
                    ind.debtRatio(), ind.currentRatio(),
                    ind.revenueYoy(), ind.netProfitYoy(), ind.opCashFlowPerShare(),
                    ind.totalAssets(), ind.totalEquity()
                ));
            }
            return db.upsertFundamentals(rows);
        } catch (Exception e) {
            LOG.warn("Refresh fundamentals failed for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private List<String> listStockCodes() {
        // 从 KlineStore 目录获取所有 CN 股票代码
        var codes = new ArrayList<String>();
        var dir = Path.of(System.getProperty("user.home"), ".freeway-agent", "market", "kline", "CN");
        try (var files = java.nio.file.Files.list(dir)) {
            files.filter(f -> f.toString().endsWith(".bin") && !f.toString().contains("_"))
                .forEach(f -> {
                    var name = f.getFileName().toString();
                    codes.add(name.substring(0, name.length() - 4));
                });
        } catch (Exception e) {
            LOG.warn("Failed to list stock codes: {}", e.getMessage());
        }
        return codes;
    }

    private FinDataStore.FundRow parseFundRow(String code, String json) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            if (o == null) return null;
            String ds = o.getString("reportDate");
            if (ds == null) return null;
            return new FinDataStore.FundRow(code, "CN", ds.substring(0, 10),
                dbl(o, "revenue"), dbl(o, "netProfit"), dbl(o, "roe"),
                dbl(o, "eps"), dbl(o, "bps"),
                dbl(o, "grossMargin"), dbl(o, "netMargin"),
                dbl(o, "debtRatio"), dbl(o, "currentRatio"),
                dbl(o, "revenueYoy"), dbl(o, "netProfitYoy"),
                dbl(o, "opCashFlowPerShare"), dbl(o, "totalAssets"), dbl(o, "totalEquity"));
        } catch (Exception e) {
            return null;
        }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }
}
