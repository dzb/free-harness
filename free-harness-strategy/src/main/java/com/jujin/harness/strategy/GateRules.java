package com.jujin.harness.strategy;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;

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
public final class GateRules {

    private GateRules() {}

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
            // 复核(2026-11-01): 旧实现扫全部 16 个季度(4 年), 任一年报出过一次 -30% 就永久
            // 记账 — 一只股票"曾经差过一年"会在其后数年持续被挡(实测 2026-10-30 拒掉 3051/5533
            // = 55% 的股票)。现按最近 N 个季度只看"近期恶化", N 由 value.gateDeclineQuarters
            // 控制, 默认 16 保持旧行为; 标定时用 4/6 观察。
            int declineQuarters = Integer.getInteger("value.gateDeclineQuarters", 16);
            int fromIdx = Math.max(0, quarters.size() - declineQuarters);
            int bigDeclines = 0;
            for (int i = quarters.size() - 1; i >= fromIdx; i--) {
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

    // ═══════════════════════════════════════════════════════════════
    // 资产类别门禁 — "这个策略的标的长什么样"
    //
    // 质量门禁(valueQualityPass)回答"财务是否健康"；这一层回答"是不是价值类标的"。
    // 旧实现只靠价值/估值两个综合分做阈值，池子里混进了不少"便宜但没分红的高估值成长"
    // 与"一次性便宜但盈利在下滑"的票。价值逆向的标的必须同时满足：
    //   ① 便宜：便宜度（PE/PB 强度均值）≥ cheapMin（默认 60 ≈ PE≤15 / PB≤2.2 量级）
    //   ② 有分红：股息率 ≥ 1%（DIVIDEND 强度 ≥ 20）；缺失视为不合格
    //   ③ 不是高估值故事：PS 强度 ≤ psMax（默认 65 ≈ PS≤3.2）
    //   ④ 盈利质量底线：ROE 强度 ≥ roeMin（默认 15 ≈ ROE≥6%），缺失不拦
    // 全部可用 -Dvalue.class* 覆盖；-Dvalue.classOn=0 关闭（回到旧口径）。
    // ═══════════════════════════════════════════════════════════════
    private static final boolean VALUE_CLASS_ON =
        !"0".equals(com.jujin.harness.market.CalibrationSettings.str("value.classOn", "1"));
    private static final double VALUE_CLASS_CHEAP =
        com.jujin.harness.market.CalibrationSettings.num("value.classCheap", 60);
    private static final double VALUE_CLASS_DIV =
        com.jujin.harness.market.CalibrationSettings.num("value.classDiv", 20);
    private static final double VALUE_CLASS_PS_MAX =
        com.jujin.harness.market.CalibrationSettings.num("value.classPsMax", 65);
    private static final double VALUE_CLASS_ROE =
        com.jujin.harness.market.CalibrationSettings.num("value.classRoe", 15);

    /**
     * 价值类标的门禁 — 见上。因子强度口径: PE/PB/PS 均为"绝对估值强度"(0 便宜 / 100 贵)，
     * DIVIDEND/ROE 为"越高越好"的强度。
     */
    public static boolean valueClassPass(StockFactors f) {
        return valueClassRejectReason(f) == ValueClassReject.PASS
            || valueClassRejectReason(f) == ValueClassReject.OFF;
    }

    /** 门禁细分原因：缺失与越界分开，便于统计和解释拒绝。 */
    public enum ValueClassReject {
        OFF, PASS, MISSING_VALUATION, NOT_CHEAP, PS_TOO_HIGH,
        MISSING_DIVIDEND, DIVIDEND_TOO_LOW, ROE_TOO_LOW;

        public boolean missing() {
            return this == MISSING_VALUATION || this == MISSING_DIVIDEND;
        }
    }

    public static ValueClassReject valueClassRejectReason(StockFactors f) {
        if (!VALUE_CLASS_ON) return ValueClassReject.OFF;
        if (f == null) return ValueClassReject.MISSING_VALUATION;
        boolean hasPe = f.has(Factor.PE), hasPb = f.has(Factor.PB);
        if (!hasPe && !hasPb) return ValueClassReject.MISSING_VALUATION;
        double sum = 0; int n = 0;
        if (hasPe) { sum += 100 - f.get(Factor.PE); n++; }
        if (hasPb) { sum += 100 - f.get(Factor.PB); n++; }
        if (n == 0 || sum / n < VALUE_CLASS_CHEAP) return ValueClassReject.NOT_CHEAP;
        if (f.has(Factor.PS) && f.get(Factor.PS) > VALUE_CLASS_PS_MAX)
            return ValueClassReject.PS_TOO_HIGH;
        if (!f.has(Factor.DIVIDEND)) return ValueClassReject.MISSING_DIVIDEND;
        if (f.get(Factor.DIVIDEND) < VALUE_CLASS_DIV)
            return ValueClassReject.DIVIDEND_TOO_LOW;
        if (f.has(Factor.ROE) && f.get(Factor.ROE) < VALUE_CLASS_ROE)
            return ValueClassReject.ROE_TOO_LOW;
        return ValueClassReject.PASS;
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }
}
