package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 估值打分 — 把"便宜度"做成 0-100 的独立打分轴，供价值/GARP 选股共用。
 *
 * <h3>核心信号（均可由本地缓存 point-in-time 计算，无额外网络依赖）</h3>
 * <pre>
 *   TTM PE 便宜度 : price / TTM EPS        PE≤10→100, PE≥35→0
 *   52周价位居中   : (price-low)/(high-low) 越接近52周低点分越高
 *   PB 便宜度      : price / BPS            PB≤1→100, PB≥4→0   (数据源就绪自动纳入)
 *   股息率         : 股息率/5%              ≥5%→100            (数据源就绪自动纳入)
 * </pre>
 *
 * <p>各因子缺省(null/非法)时自动跳过，最终取可用因子的均值；
 * 完全无数据时返回中性 50（与 tech/fund/sent/flow 的基准一致），不惩罚。
 *
 * <p>本工具只依赖本地缓存、用 TTM EPS 做口径正确的 PE，且作为统一轴被价值与 GARP 共用，
 * 而不是仅作为 GARP 的近似 ±微调。
 */
public final class ValuationScoreUtil {

    private ValuationScoreUtil() {}

    // ── 估值锚点（A股价值区间经验值，可按需调参）──
    private static final double PE_CHEAP = 10, PE_EXPENSIVE = 35;
    private static final double PB_CHEAP = 1.0, PB_EXPENSIVE = 4.0;
    private static final double DIV_YIELD_REF = 5.0; // 股息率≥5% → 满分

    /**
     * 估值综合分 (0-100, 基准 50)。
     * 各因子缺省(null/非法)时自动跳过，最终取可用因子的均值。
     */
    public static double score(Double peTtm, Double pb, Double priceRank52w, Double dividendYield) {
        var parts = new ArrayList<Double>();

        if (peTtm != null && peTtm > 0) {
            parts.add(scale(peTtm, PE_CHEAP, PE_EXPENSIVE));
        }
        if (pb != null && pb > 0) {
            parts.add(scale(pb, PB_CHEAP, PB_EXPENSIVE));
        }
        if (priceRank52w != null && priceRank52w >= 0 && priceRank52w <= 1) {
            parts.add((1 - priceRank52w) * 100);
        }
        if (dividendYield != null && dividendYield > 0) {
            parts.add(clamp(dividendYield / DIV_YIELD_REF * 100));
        }

        if (parts.isEmpty()) return 50;
        double sum = 0;
        for (double p : parts) sum += p;
        return clamp(sum / parts.size());
    }

    /** 把某指标按 [cheap, expensive] 线性映射为 100→0 的便宜度分。 */
    private static double scale(double v, double cheap, double expensive) {
        double t = (expensive - v) / (expensive - cheap);
        return clamp(t * 100);
    }

    /**
     * 把估值轴按权重并入风格综合分。
     *
     * <p>非破坏性：只在外层做线性混合，不改动 StrategyDef 的 4 维校准权重，
     * 因此已持久化的校准结果继续有效。估值权重建议：价值型 0.35 / GARP 0.20 / 动量 0。
     */
    public static double blendStyle(double baseStyleScore, double valuationScore, double valuationWeight) {
        if (valuationWeight <= 0) return clamp(baseStyleScore);
        return clamp(baseStyleScore * (1 - valuationWeight) + valuationScore * valuationWeight);
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }

    // ═══════════════════════════════════════════════════
    // 由本地数据解析估值输入（point-in-time）
    // ═══════════════════════════════════════════════════

    /**
     * 由 K线最近 ~250 根 bar 算 52周价位排名（0=52周最低, 1=52周最高）。
     * 数据不足返回 null。
     */
    public static Double priceRank52w(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < 20) return null;
        int n = Math.min(bars.size(), 250);
        double last = bars.get(bars.size() - 1).close().doubleValue();
        if (last <= 0) return null;
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 0.5;
        return clamp01((last - lo) / (hi - lo));
    }

    /**
     * 由 FinDataStore 的 H2 历史行算 TTM EPS。
     *
     * <p>数据源 EPS 为单期值（非累计），多数股票仅有 Q1+年报，缺少 Q2/Q3。
     * 因此不做累计分解，直接用最近年报 EPS 作为 TTM；若有更新的 Q1 可滚动调整。
     *
     * <p>算法：
     * <ol>
     *   <li>取最近一份年报 (12-31) → TTM 基准
     *   <li>若有比该年报更新的 Q1 (03-31)，且存在年报同年份的 Q1：
     *       TTM = 年报EPS − 旧Q1 + 新Q1（用增量滚动，避免年报日期过旧）
     *   <li>无年报时回退到最近一期 EPS
     * </ol>
     */
    public static Double ttmEpsFromCacheLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) return null;

        // Parse & deduplicate by reportDate (JSONL may have dupes from append-only writes)
        Map<LocalDate, Double> unique = new java.util.LinkedHashMap<>();
        for (String line : lines) {
            try {
                JsonObject o = JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                Object epsObj = o.get("eps");
                if (ds == null || epsObj == null) continue;
                double eps = Double.parseDouble(epsObj.toString());
                if (eps <= 0) continue;
                LocalDate d = LocalDate.parse(ds.substring(0, 10));
                unique.put(d, eps);  // last write wins for same date
            } catch (Exception ignored) {}
        }
        if (unique.isEmpty()) return null;

        var rows = new ArrayList<>(unique.entrySet());
        rows.sort(Map.Entry.comparingByKey());

        // Find latest annual (12-31) report
        Double annualEps = null;
        LocalDate annualDate = null;
        for (int i = rows.size() - 1; i >= 0; i--) {
            var r = rows.get(i);
            String mmdd = r.getKey().toString().substring(5, 10);
            if ("12-31".equals(mmdd)) {
                annualEps = r.getValue();
                annualDate = r.getKey();
                break;
            }
        }

        if (annualEps == null) {
            // No annual report — fallback to latest available EPS
            return round2(rows.get(rows.size() - 1).getValue());
        }

        String annualYear = annualDate.toString().substring(0, 4);

        // Check for a Q1 newer than the annual
        Double newQ1 = null;
        for (int i = rows.size() - 1; i >= 0; i--) {
            var r = rows.get(i);
            if (r.getKey().isAfter(annualDate) && "03-31".equals(r.getKey().toString().substring(5, 10))) {
                newQ1 = r.getValue();
                break;
            }
        }

        if (newQ1 != null) {
            // Look for Q1 from the same year as the annual
            Double oldQ1 = null;
            for (var r : rows) {
                String y = r.getKey().toString().substring(0, 4);
                String mmdd = r.getKey().toString().substring(5, 10);
                if (y.equals(annualYear) && "03-31".equals(mmdd)) {
                    oldQ1 = r.getValue();
                    break;
                }
            }
            if (oldQ1 != null && oldQ1 > 0) {
                // TTM = annual - oldQ1 + newQ1 (roll forward by one quarter)
                double ttm = annualEps - oldQ1 + newQ1;
                return round2(Math.max(ttm, newQ1)); // floor at new Q1
            }
        }

        return round2(annualEps);
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
