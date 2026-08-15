package com.jujin.agent.data.fin;

import com.jujin.agent.data.client.SinaFinancialClient;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 新浪财报备份适配器 — 从 quotes.sina.cn 补填 ROE/利润率等字段。
 *
 * <p>替代 InfowayFundamentalsAdapter（速度太慢）。
 * 新浪零鉴权、延迟低，作为东财 RPT 报表的备份源。
 */
public final class SinaFundamentalsAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SinaFundamentalsAdapter.class);

    private final SinaFinancialClient client;
    private final FinDataStore finDataStore;

    /** 新浪中文科目 → H2 字段名映射。 */
    private static final Map<String, String> FIELD_MAP = new LinkedHashMap<>();
    static {
        FIELD_MAP.put("净利润", "netProfit");
        FIELD_MAP.put("营业总收入", "revenue");
        FIELD_MAP.put("基本每股收益", "eps");
        FIELD_MAP.put("每股净资产", "bps");
        FIELD_MAP.put("资产总计", "totalAssets");
        FIELD_MAP.put("负债合计", "totalLiabilities");
        FIELD_MAP.put("经营活动产生的现金流量净额", "opCashFlow");
    }

    @Inject
    public SinaFundamentalsAdapter(SinaFinancialClient client, FinDataStore finDataStore) {
        this.client = client;
        this.finDataStore = finDataStore;
    }

    /**
     * 尝试补填某股票的最新基本面孔洞。
     * 只补充东财 RPT 已存在但个别字段缺失的情况。
     */
    public void patchIfNeeded(String code) {
        try {
            var reports = client.fetch(code, SinaFinancialClient.ReportType.LRB, 2);
            if (reports.isEmpty()) return;

            var latest = reports.get(0);
            var patch = new LinkedHashMap<String, Double>();

            for (var e : FIELD_MAP.entrySet()) {
                String value = latest.items().get(e.getKey());
                if (value != null && !value.isEmpty()) {
                    try {
                        patch.put(e.getValue(), Double.parseDouble(value));
                    } catch (NumberFormatException ignored) {}
                }
            }

            if (patch.containsKey("netProfit") && patch.containsKey("totalAssets")
                    && patch.containsKey("totalLiabilities")) {
                double profit = (double) patch.get("netProfit");
                double equity = (double) patch.get("totalAssets") - (double) patch.get("totalLiabilities");
                if (equity > 0) {
                    patch.put("roe", Math.round(profit / equity * 10000) / 10000.0);
                }
            }

            if (!patch.isEmpty()) {
                finDataStore.patchLatest(code, patch);
                LOG.debug("SinaFundamentalsAdapter: patched {} fields for {}", patch.size(), code);
            }
        } catch (Exception e) {
            LOG.debug("SinaFundamentalsAdapter failed for {}: {}", code, e.getMessage());
        }
    }
}
