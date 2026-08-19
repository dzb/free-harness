package com.jujin.agent.strategy;

import com.jujin.freeway.commons.json.JsonUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 共用门禁服务 — 价值/动量策略的股票过滤逻辑，单一事实来源。
 *
 * <p>之前分别在 ScoringSignalProvider 和 BatchFactorPipeline 中各拷贝了一份，
 * 且价值门禁有 5/3 检查不一致。现统一到此。
 */
public final class GateService {

    private GateService() {}

    /**
     * 价值型质量门禁 — 五维交叉验证：
     * <ol>
     *   <li>ROE 最近一期为负 → 拒绝</li>
     *   <li>ROE 连续两期为负 → 拒绝</li>
     *   <li>净利润同比跌幅 >30%×2 → 拒绝</li>
     *   <li>现金质量 opCFps/eps < 0.3 → 拒绝（opcf=0 视为缺数据跳过）</li>
     *   <li>杠杆 totalAssets/totalEquity > 10 → 拒绝</li>
     * </ol>
     */
    public static boolean valueQualityPass(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 2) return false;
        try {
            record Q(LocalDate d, Double profit, Double roe,
                     Double opcf, Double eps, Double ta, Double te) {}
            var quarters = new ArrayList<Q>();
            for (String line : fundLines) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) continue;
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                quarters.add(new Q(
                    LocalDate.parse(ds.substring(0, 10)),
                    dbl(o, "netProfit"), dbl(o, "roe"),
                    dbl(o, "opCashFlowPerShare"), dbl(o, "eps"),
                    dbl(o, "totalAssets"), dbl(o, "totalEquity")));
            }
            if (quarters.size() < 2) return false;
            quarters.sort((a, b) -> a.d.compareTo(b.d));
            var latest = quarters.get(quarters.size() - 1);

            // 1. ROE 最近一期为负 → 拒绝
            if (latest.roe == null) return false;
            if (latest.roe <= 0) return false;

            // 2. ROE 连续两期为负 → 拒绝
            int negStreak = 0;
            for (int i = quarters.size() - 1; i >= 0; i--) {
                if (quarters.get(i).roe != null && quarters.get(i).roe <= 0) negStreak++; else break;
            }
            if (negStreak >= 2) return false;

            // 3. 净利润 YoY 同比跌幅 >30%×2 → 拒绝
            int bigDeclines = 0;
            for (int i = quarters.size() - 1; i >= 0; i--) {
                var cur = quarters.get(i);
                int mmdd = cur.d.getMonthValue() * 100 + cur.d.getDayOfMonth();
                for (int j = i - 1; j >= 0; j--) {
                    var prev = quarters.get(j);
                    if (prev.d.getMonthValue() * 100 + prev.d.getDayOfMonth() == mmdd
                            && prev.profit != null && prev.profit > 0
                            && cur.profit != null) {
                        if ((cur.profit - prev.profit) / prev.profit < -0.30) bigDeclines++;
                        break;
                    }
                }
            }
            if (bigDeclines >= 2) return false;

            // 4. 现金质量: opCFps/eps < 0.3 → 利润无现金支撑 (opcf=0 视为缺数据跳过)
            if (latest.eps != null && latest.opcf != null
                    && latest.eps > 0 && latest.opcf != 0) {
                if (latest.opcf / latest.eps < 0.3) return false;
            }

            // 5. 杠杆: totalAssets/totalEquity > 10 → 极高杠杆
            if (latest.ta != null && latest.te != null
                    && latest.ta > 0 && latest.te > 0) {
                if (latest.ta / latest.te > 10) return false;
            }

            return true;
        } catch (Exception e) {
            return false; // 数据异常不得绕过质量门禁
        }
    }

    /**
     * 价值型规模门禁 — 需连续两年营收 >100 亿。
     * 无数据时不拦截。
     */
    public static boolean valueScalePass(List<String> fundLines) {
        if (fundLines == null || fundLines.size() < 2) return false;
        try {
            var annualRevs = new ArrayList<Double>();
            for (String line : fundLines) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) continue;
                String ds = o.getString("reportDate");
                if (ds == null || !ds.substring(5, 10).equals("12-31")) continue;
                Double rev = dbl(o, "revenue");
                if (rev != null && rev > 0) annualRevs.add(rev);
            }
            if (annualRevs.isEmpty()) return false;
            if (annualRevs.size() == 1) return annualRevs.get(0) >= 20_000_000_000.0;
            for (double rev : annualRevs) {
                if (rev < 10_000_000_000.0) return false;
            }
            return true;
        } catch (Exception e) { return false; }
    }

    /**
     * 动量型轻量质量门禁 — 排除巨亏股和高杠杆垃圾股。
     * 只看最近两期数据。
     */
    public static boolean momentumQualityPass(List<String> fundLines) {
        if (fundLines == null || fundLines.isEmpty()) return false;
        try {
            for (String line : fundLines.subList(0, Math.min(2, fundLines.size()))) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) continue;
                Double roe = dbl(o, "roe");
                Double debt = dbl(o, "debtRatio");
                if (roe != null && roe < -10) return false;
                if (debt != null && debt > 80) return false;
            }
            return true;
        } catch (Exception e) { return false; }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }
}
