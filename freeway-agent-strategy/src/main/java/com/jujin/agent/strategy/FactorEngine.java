package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.FundamentalsRefreshService;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 客观因子引擎 — 从本地缓存一次性算出 {@link StockFactors}(各因子 0-100 强度)。
 *
 * <p>三种投资哲学共享同一份因子;因子强度保持客观(越高=该因子越显著),
 * "好/坏"由哲学用符号决定。所有输入均来自现有数据层,无新增网络依赖。
 *
 * <p>强度归一化区间基于 A 股实际分布经验值:
 * <pre>
 *   PE:  [5, 40]   → 0-100  (越高越贵)
 *   PB:  [0.5, 5]  → 0-100  (越高越贵)
 *   PS:  [0.3, 5]  → 0-100  (越高越贵, 市销率偏低因营收基数大)
 *   ROE: [0, 40%]  → 0-100  (越高越好, 40%封顶=A股高ROE上限)
 *   毛利率: [0, 60%] → 0-100 (60%封顶=高毛利消费/医药)
 *   净利率: [0, 40%] → 0-100
 *   负债率: [0, 100%]→ 0-100 (越高杠杆越大)
 *   流动比: [0, 3]   → 0-100
 *   EPS增长: [-50%, +50%] → 0-100
 *   营收增长: 同上
 *   动量(半年收益): [-30%, +50%] → 0-100
 *   资金流: 近5日主力方向 → 0-100 (全流入=100, 全流出=0)
 *   股息率: [0, 5%] → 0-100 (越高分红越多)
 * </pre>
 *
 * <p>Freeway 约定: 构造函数 {@code @Inject}, 全部经 IoC 装配, 不手动 new。
 */
public final class FactorEngine {

    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final FundFlowCache fundFlowCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;
    private final SectorRSService sectorRSService;
    private final FundamentalsRefreshService fundamentalsRefreshService;


    @Inject
    public FactorEngine(KlineStore klineStore,
                        FinDataStore finDataStore,
                        FundFlowCache fundFlowCache,
                        NewsCache newsCache,
                        SectorHeatService sectorHeatService,
                        SectorRSService sectorRSService,
                        FundamentalsRefreshService fundamentalsRefreshService) {
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.fundFlowCache = fundFlowCache;
        this.newsCache = newsCache;
        this.sectorHeatService = sectorHeatService;
        this.sectorRSService = sectorRSService;
        this.fundamentalsRefreshService = fundamentalsRefreshService;
    }

    /** 算某股票在 asOf 时点的全部客观因子强度。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf) {
        var fundLines = finDataStore.queryHistory(stock.code(), asOf, 90, 16);
        fundamentalsRefreshService.ensureFresh(stock.code());
        return computeWithData(stock, asOf, fundLines);
    }

    /** 使用预取的基本面数据（回测加速：避免门禁+因子计算重复查库）。 */
    public StockFactors compute(StockIdentity stock, LocalDate asOf, List<String> preFetchedFundLines) {
        return computeWithData(stock, asOf, preFetchedFundLines);
    }

    private StockFactors computeWithData(StockIdentity stock, LocalDate asOf, List<String> fundLines) {
        Map<Factor, Double> f = new EnumMap<>(Factor.class);

        var bars = klineStore.query(stock.code(), Market.CN, KlineStore.Period.DAILY,
            asOf.minusDays(400), asOf);

        // 艾古位置感知: 52周价格位置 0.0-1.0, 用于修正量价因子方向（外部作用域）
        double pricePos52w = 0.5;
        if (bars != null && !bars.isEmpty()) {
            double price = bars.get(bars.size() - 1).close().doubleValue();
            if (price > 0) {
                if (bars.size() >= 20) {
                    pricePos52w = VolumePriceClassifier.calcPricePos52w(bars);
                }

                if (bars.size() >= 120) {
                    f.put(Factor.MOMENTUM, momentumIntensity(bars));
                    f.put(Factor.PRICE52W, price52wIntensity(bars));
                }
                if (bars.size() >= 20) {
                    f.put(Factor.VOLUME, volumeIntensity(bars));
                }
                // 量价背离: 价涨量缩=衰竭, 价跌量增=吸筹
                if (bars.size() >= 20) {
                    f.put(Factor.VOL_PRICE_DIV, volPriceDivergence(bars, pricePos52w));
                }

                // 艾古理论因子（复用同一批 bars）
                // 反者道之动: 动量极值→反转概率（需≥120根bars=momentum已算）
                if (bars.size() >= 120) {
                    double mom = momentumRaw(bars); // 复用动量原始值
                    f.put(Factor.REVERSAL, reversalIntensity(mom));
                }
                // 庄影吸筹: 缩量收敛后放量突破（位置感知）
                if (bars.size() >= 60) {
                    f.put(Factor.ACCUMULATION, accumulationIntensity(bars, pricePos52w));
                }
                // 路线图阶段: 250日结构分析（含缩量底预检查）
                if (bars.size() >= 250) {
                    f.put(Factor.ROADMAP, roadmapStage(bars, pricePos52w));
                }

                // 估值: TTM PE（复用 fundLines）
                // 负利润闸门: 最新季报亏损时不计算PE, 避免TTM聚合掩盖当前亏损
                boolean latestLossMaking = latestHasLoss(fundLines);
                Double ttmEps = ValuationScoreUtil.ttmEpsFromCacheLines(fundLines);
                if (!latestLossMaking && ttmEps != null && ttmEps > 0) {
                    f.put(Factor.PE, peIntensity(price / ttmEps));
                }

                // 基本面 + 成长 + 稳定性 + PS + 股息率（复用 fundLines）
                computeFundamentals(fundLines, price, f);
            }
        }

        // 情绪
        double sent = ScoreUtils.scoreSentiment(newsCache.query(stock.code(), asOf));
        f.put(Factor.SENTIMENT, sent);

        // 资金流: 近5日主力方向
        computeFlow(stock.code(), asOf, f);

        // 板块热度
        double heat = sectorHeatService.getStockSectorHeat(stock.code());
        if (heat > 0) {
            f.put(Factor.SECTOR_HEAT, heat * 100);
        }

        // 板块 RS 加速度 (60→10 天): 价值逆向择时信号。静默失败，务必不阻塞选股管线。
        try {
            double rsAccel = sectorRSService.getStockRSAccel(stock.code(), asOf);
            if (rsAccel != Factor.NEUTRAL) {
                f.put(Factor.SECTOR_RS_ACCEL, rsAccel);
            }
        } catch (Exception ignored) {
        }

        // 交互因子: TRUE_PROFIT = min(CASH_QUALITY, ROE)
        if (f.containsKey(Factor.CASH_QUALITY) && f.containsKey(Factor.ROE)) {
            f.put(Factor.TRUE_PROFIT, Math.min(f.get(Factor.CASH_QUALITY), f.get(Factor.ROE)));
        }
        // 动量增强: 量价确认 + 加速度 + 板块领导力
        if (f.containsKey(Factor.MOMENTUM) && f.containsKey(Factor.VOLUME)) {
            double confirmed = f.get(Factor.MOMENTUM) * (1 + (f.get(Factor.VOLUME) - 50) / 100);
            f.put(Factor.MOMENTUM_CONFIRMED, clamp(confirmed));
        }
        if (bars != null && bars.size() >= 120) {
            double m20 = momentumRaw20(bars);
            double m60 = momentumRaw60(bars);
            f.put(Factor.MOMENTUM_ACCEL, clamp((m20 - m60 + 0.2) / 0.4 * 100));
        }
        // 板块领导力: 个股20日涨跌幅 − 所属板块涨跌幅 = 超额收益
        if (bars != null && bars.size() >= 20) {
            double stockChg = momentumRaw20(bars);  // 个股近20日收益
            double sectorChg = sectorHeatService.getStockSectorHeat(stock.code()); // 板块涨跌
            double leadership = stockChg - sectorChg;
            f.put(Factor.MOMENTUM_LEADERSHIP, clamp((leadership + 0.15) / 0.30 * 100));
        }

        return StockFactors.of(f);
    }

    // ═══════════════════════════════════════════════════
    // 基本面: PB/ROE/毛利/净利/负债/流动 + PS + 股息 + 成长 + 稳定性
    // ═══════════════════════════════════════════════════

    private void computeFundamentals(List<String> lines, double price,
                                      Map<Factor, Double> f) {
        if (lines.isEmpty()) return;

        var sorted = dedupAndSort(lines);
        if (sorted.isEmpty()) return;

        // 最新一期基本面快照
        Fund latest = parseFund(sorted.get(sorted.size() - 1).getValue());
        // 负净资产/微权益闸门: totalEquity<1亿 → ROE/PB等指标无意义
        boolean insolvent = latest != null
            && latest.totalEquity != null && latest.totalEquity < 1_0000_0000;
        if (latest != null) {

            if (latest.bps != null && latest.bps > 0) {
                f.put(Factor.PB, insolvent ? 0 : pbIntensity(price / latest.bps));
            }
            // ROE 可信度: netProfit≤0 时 API 数据可能异常(如亏损但报+1007% ROE)
            boolean roeTrusted = !insolvent && latest.roe != null
                && latest.netProfit != null && latest.netProfit > 0;
            f.put(Factor.ROE, roeTrusted ? pctIntensity(latest.roe, 40) : 0.0);
            if (latest.grossMargin != null) f.put(Factor.GROSS_MARGIN, insolvent ? 0 : pctIntensity(latest.grossMargin, 60));
            if (latest.netMargin != null) f.put(Factor.NET_MARGIN, insolvent ? 0 : pctIntensity(latest.netMargin, 40));
            if (latest.debtRatio != null) f.put(Factor.DEBT, insolvent ? 0 : pctIntensity(latest.debtRatio, 100));
            if (latest.currentRatio != null) f.put(Factor.CURRENT_RATIO, insolvent ? 0 : pctIntensity(latest.currentRatio, 3));

            // PS 市销率: shares=netProfit/EPS → PS=price/(revenue/shares)
            if (!insolvent
                    && latest.revenue != null && latest.revenue > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && latest.eps != null && latest.eps > 0) {
                double shares = latest.netProfit / latest.eps;
                double revenuePerShare = latest.revenue / shares;
                if (revenuePerShare > 0) {
                    double ps = price / revenuePerShare;
                    f.put(Factor.PS, psIntensity(ps));
                }
            }

            // 股息率: 年报 EPS × 30% 估算每股股息（A股平均分红率）
            // 仅对企业有持续盈利的股票生效; EPS≤0 的不参与
            if (latest.eps != null && latest.eps > 0
                    && latest.netProfit != null && latest.netProfit > 0
                    && price > 0) {
                double estDividend = latest.eps * 0.30;
                double yield = estDividend / price * 100;
                f.put(Factor.DIVIDEND, pctIntensity(yield, 5)); // 5%=满分
            }
        }

        // 成长: 匹配同季 (mm-dd) 做 YoY
        if (insolvent) zeroOut(f, Factor.EPS_GROWTH, Factor.REV_GROWTH, Factor.STABILITY,
            Factor.REVENUE_SCALE, Factor.ASSET_SCALE,
            Factor.TRUE_PROFIT, Factor.ROA, Factor.CASH_QUALITY,
            Factor.ACCUMULATION, Factor.ROADMAP);
        else {
            computeGrowth(sorted, f);
            computeStability(sorted, f);

            // 规模因子 + 深度质量因子（12字段补全后新增）
            if (latest != null) {
                if (latest.revenue != null && latest.revenue > 0) {
                    f.put(Factor.REVENUE_SCALE, scaleIntensity(latest.revenue));
                }
                if (latest.bps != null && latest.bps > 0 && latest.eps != null && latest.eps > 0
                        && latest.netProfit != null && latest.netProfit > 0) {
                    double shares = latest.netProfit / latest.eps;
                    double derivedEquity = shares * latest.bps;
                    f.put(Factor.ASSET_SCALE, scaleIntensity(derivedEquity));
                }
                // 深度质量: 从 JSON 提取 balance sheet + cash flow 字段
                String latestJson = sorted.get(sorted.size() - 1).getValue();
                computeDeepQuality(latestJson, latest.revenue, latest.netProfit, latest.eps, f);
            }
        }
    }

    private static void zeroOut(Map<Factor, Double> f, Factor... factors) {
        for (var x : factors) f.put(x, 0.0);
    }

    /** 现金质量 / 资产周转率 / 权益乘数 / ROA（依赖 balance sheet + cash flow）。 */
    private void computeDeepQuality(String json, Double revenue, Double netProfit,
                                     Double eps, Map<Factor, Double> f) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            // 总资产 / 归母权益（优先 API 直接值，无则用 bps 推导）
            Double ta = dbl(o, "totalAssets");
            Double te = dbl(o, "totalEquity");
            // 每股经营现金流
            Double ocfs = dbl(o, "opCashFlowPerShare");

            // ROA = netProfit / totalAssets
            if (ta != null && ta > 0 && netProfit != null && netProfit > 0) {
                double roa = netProfit / ta * 100; // %
                f.put(Factor.ROA, pctIntensity(roa, 20));
            }
            // Asset turnover = revenue / totalAssets
            if (ta != null && ta > 0 && revenue != null && revenue > 0) {
                double turnover = revenue / ta;
                f.put(Factor.ASSET_TURNOVER, clamp(turnover / 3.0 * 100));
            }
            // Equity multiplier = totalAssets / totalEquity  (higher = more leverage)
            if (ta != null && ta > 0 && te != null && te > 0) {
                double em = ta / te;
                f.put(Factor.EQUITY_MULTIPLIER, clamp((em - 1) / 9.0 * 100));
            }
            // Cash quality = opCashFlowPerShare / eps
            if (ocfs != null && eps != null && eps > 0) {
                double cq = ocfs / eps;
                f.put(Factor.CASH_QUALITY, clamp(cq * 100));
            }
            // 行业盈利增速: 个股 netProfitYoy 作代理 (后续升级按概念标签聚合)
            Double npy = dbl(o, "netProfitYoy");
            if (npy != null) f.put(Factor.SECTOR_EARNINGS, pctIntensity(Math.max(npy, 0), 50));
        } catch (Exception ignored) {}
    }

    // ═══════════════════════════════════════════════════
    // 资金流因子: 解析 FundFlowCache 近5日内容
    // ═══════════════════════════════════════════════════

    void computeFlow(String code, LocalDate asOf, Map<Factor, Double> f) {
        var lines = fundFlowCache.query(code, asOf);
        if (lines.isEmpty()) return;

        int inflow = 0, outflow = 0;
        for (int i = Math.max(0, lines.size() - 5); i < lines.size(); i++) {
            String content = lines.get(i);
            if (content == null) continue;
            if (content.contains("主力流入")) inflow++;
            else if (content.contains("主力流出")) outflow++;
        }

        int total = inflow + outflow;
        if (total == 0) return;

        // 全流入=100, 全流出=0, 中性=50
        double score = 50 + (inflow - outflow) * 50.0 / total;
        f.put(Factor.FLOW, clamp(score));
    }

    // ═══════════════════════════════════════════════════
    // 去重/排序/解析
    // ═══════════════════════════════════════════════════

    private static List<Map.Entry<LocalDate, String>> dedupAndSort(List<String> lines) {
        var map = new LinkedHashMap<LocalDate, String>();
        for (String line : lines) {
            try {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                LocalDate d = LocalDate.parse(ds.substring(0, 10));
                map.put(d, line);
            } catch (Exception ignored) {}
        }
        return map.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .collect(Collectors.toList());
    }

    private void computeGrowth(List<Map.Entry<LocalDate, String>> sorted,
                                Map<Factor, Double> f) {
        if (sorted.size() < 2) return;

        var latest = sorted.get(sorted.size() - 1);
        String mmdd = latest.getKey().toString().substring(5, 10);
        String year = latest.getKey().toString().substring(0, 4);
        Fund latestFund = parseFund(latest.getValue());
        if (latestFund == null) return;

        for (int i = sorted.size() - 2; i >= 0; i--) {
            var cand = sorted.get(i);
            String cMmdd = cand.getKey().toString().substring(5, 10);
            String cYear = cand.getKey().toString().substring(0, 4);
            if (cMmdd.equals(mmdd) && !cYear.equals(year)) {
                Fund yearAgo = parseFund(cand.getValue());
                if (yearAgo == null) break;
                if (latestFund.eps != null && yearAgo.eps != null && yearAgo.eps > 0) {
                    double growth = (latestFund.eps - yearAgo.eps) / yearAgo.eps;
                    f.put(Factor.EPS_GROWTH, pctIntensity(growth * 100, 50));
                }
                if (latestFund.revenue != null && yearAgo.revenue != null && yearAgo.revenue > 0) {
                    double growth = (latestFund.revenue - yearAgo.revenue) / yearAgo.revenue;
                    f.put(Factor.REV_GROWTH, pctIntensity(growth * 100, 50));
                }
                break;
            }
        }
    }

    private void computeStability(List<Map.Entry<LocalDate, String>> sorted,
                                   Map<Factor, Double> f) {
        var roes = new ArrayList<Double>();
        for (var e : sorted) {
            Fund fu = parseFund(e.getValue());
            if (fu != null && fu.roe != null) roes.add(fu.roe);
        }
        if (roes.size() >= 3) {
            double mean = roes.stream().mapToDouble(Double::doubleValue).average().orElse(0);
            double var = roes.stream().mapToDouble(r -> (r - mean) * (r - mean)).average().orElse(0);
            double std = Math.sqrt(var);
            f.put(Factor.STABILITY, clamp((20 - std) / 20 * 100));
        }
    }

    // ═══════════════════════════════════════════════════
    // 强度归一化 (0-100, 越高=因子越显著)
    // ═══════════════════════════════════════════════════

    /** PE 强度: [5,40] → 0-100。5 以下极便宜(0),40 以上极贵(100)。 */
    /** 微权益/资不抵债: totalEquity<1亿 → PE 无意义。 */
    private static boolean latestHasLoss(List<String> lines) {
        if (lines == null || lines.isEmpty()) return false;
        String last = lines.get(lines.size() - 1);
        Fund f = parseFund(last);
        return f != null && f.totalEquity != null && f.totalEquity < 1_0000_0000;
    }

    private static double peIntensity(double pe) {
        return clamp((pe - 5) / (40 - 5) * 100);
    }

    /** PB 强度: [0.5,5] → 0-100。0.5 以下破净(0),5 以上极贵(100)。 */
    private static double pbIntensity(double pb) {
        return clamp((pb - 0.5) / (5 - 0.5) * 100);
    }

    /** PS 强度: [0.3,5] → 0-100。0.3 以下极便宜,5 以上极贵。 */
    private static double psIntensity(double ps) {
        return clamp((ps - 0.3) / (5 - 0.3) * 100);
    }

    /**
     * 百分比强度归一化。full 为该指标的经验上限,full 以上=100。
     * <pre>
     *   ROE full=40        A股 ROE 实际分布多在 [0,25], 40 为高ROE上限
     *   毛利率 full=60      毛利率分布宽, 60%+ 属高毛利消费/医药
     *   净利率 full=40      40%+ 属极优质
     *   负债率 full=100     100% 杠杆上限
     *   流动比 full=3       3倍流动比已很安全
     *   增速 full=50        50% YoY增速上限(超出即满分)
     *   股息率 full=5       5%=满分(年化5%已很高)
     * </pre>
     */
    private static double pctIntensity(Double pct, double full) {
        if (pct == null) return Factor.NEUTRAL;
        return clamp(pct / full * 100);
    }

    /** 动量强度: 约半年(120根日K)收益, [-30%,+50%] → 0-100。调用前已确认 bars≥120。 */
    private static double momentumIntensity(List<? extends KLineBar> bars) {
        double ret = momentumRaw(bars);
        return clamp((ret + 0.3) / (0.5 + 0.3) * 100);
    }

    /** 52周价位强度: 0=52周最低,100=52周最高。 */
    private static double price52wIntensity(List<? extends KLineBar> bars) {
        int n = Math.min(bars.size(), 250);
        double last = bars.get(bars.size() - 1).close().doubleValue();
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = bars.size() - n; i < bars.size(); i++) {
            double c = bars.get(i).close().doubleValue();
            if (c > 0) { lo = Math.min(lo, c); hi = Math.max(hi, c); }
        }
        if (hi <= lo) return 50;
        return clamp((last - lo) / (hi - lo) * 100);
    }

    /**
     * 量能强度: 今日成交/20日均量, [0.5,2] → 0-100。
     * <p>保持客观中性: 放量=高分, 缩量=低分。
     * 策略通过自身权重决定如何解读（Momentum喜欢放量, VALUE通过逆击/供应消耗等因子实现位置感知）。
     */
    private static double volumeIntensity(List<? extends KLineBar> bars) {
        int n = bars.size();
        double today = bars.get(n - 1).volume();
        double sum = 0;
        for (int i = n - 20; i < n; i++) sum += bars.get(i).volume();
        double avg = sum / 20;
        if (avg <= 0) return Factor.NEUTRAL;
        return clamp((today / avg - 0.5) / (2 - 0.5) * 100);
    }

    /**
     * 量价背离强度 (0-100): 价量同向→0, 价量反向→100。
     *
     * <p>20日价格变化率 vs 近5日/20日均量变化率之差 × 150, clamp [0,100]。
     * 价涨量缩 = 衰竭信号, 价跌量增 = 吸筹信号 — 都是高背离强度。
     *
     * <p>艾古位置感知修正:
     * <ul>
     *   <li>极端高位(>0.85)缩量上涨 = 兑卦(虚中之实), 抛压极轻→不视为负面背离</li>
     *   <li>低位(<0.30)价涨量缩 = 真正的衰竭背离</li>
     * </ul>
     */
    private static double volPriceDivergence(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double pNow = bars.get(n - 1).close().doubleValue();
        double pPast = bars.get(n - 20).close().doubleValue();
        if (pPast <= 0) return Factor.NEUTRAL;
        double pChg = (pNow - pPast) / pPast;

        double vSum5 = 0, vSum20 = 0;
        for (int i = n - 5; i < n; i++) vSum5 += bars.get(i).volume();
        for (int i = n - 20; i < n; i++) vSum20 += bars.get(i).volume();
        double vAvg5 = vSum5 / 5;
        double vAvg20 = vSum20 / 20;
        if (vAvg20 <= 0) return Factor.NEUTRAL;
        double vChg = (vAvg5 - vAvg20) / vAvg20;

        // 背离 = 价变化率 − 量变化率; 同向→0, 反向→非零
        double div = pChg - vChg;

        // 艾古修正: 极端高位缩量上涨 ≠ 背离(兑卦虚中之实), 降低背离强度
        if (pricePos52w > 0.85 && pChg > 0 && vChg < 0) {
            // 高位+价涨+量缩: 兑卦, 抛压轻, 背离强度减半
            return clamp(Math.abs(div) * 75);
        }

        return clamp(Math.abs(div) * 150);
    }

    // ═══════════════════════════════════════════════════
    // 艾古理论因子
    // ═══════════════════════════════════════════════════

    /** 原始动量(约半年收益%)。 */
    private static double momentumRaw(List<? extends KLineBar> bars) {
        double now = bars.get(bars.size() - 1).close().doubleValue();
        double past = bars.get(bars.size() - 120).close().doubleValue();
        if (past <= 0) return 0;
        return now / past - 1;
    }

    /** 20日动量(短期趋势)。 */
    private static double momentumRaw20(List<? extends KLineBar> bars) {
        int n = bars.size();
        double now = bars.get(n - 1).close().doubleValue();
        double past = bars.get(Math.max(0, n - 20)).close().doubleValue();
        return past > 0 ? now / past - 1 : 0;
    }

    /** 60日动量(中期趋势)。 */
    private static double momentumRaw60(List<? extends KLineBar> bars) {
        int n = bars.size();
        double now = bars.get(n - 1).close().doubleValue();
        double past = bars.get(Math.max(0, n - 60)).close().doubleValue();
        return past > 0 ? now / past - 1 : 0;
    }

    /** 反者道之动: |动量| 越大, 趋势确认→反转概率越高。0=无反转信号, 100=极值待反转。 */
    private static double reversalIntensity(double momRaw) {
        double absMom = Math.abs(momRaw);  // 0% ~ 50%+
        // 涨幅绝对值越大→越极端→反转概率越高
        return clamp(absMom / 0.50 * 100);
    }

    /**
     * 庄影吸筹: 缩量窄幅整理 → 突然放量突破。
     * <p>得分 = 振幅收敛分(40) + 量能突破分(40) + 方向分(20).
     *
     * <p>艾古位置感知修正:
     * <ul>
     *   <li>低位缩量盘整 = 筑底(加分)</li>
     *   <li>高位缩量盘整 = 暗渡陈仓出货(减分)</li>
     * </ul>
     */
    private static double accumulationIntensity(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double todayVol = bars.get(n - 1).volume();
        double todayClose = bars.get(n - 1).close().doubleValue();
        double yesterdayClose = bars.get(n - 2).close().doubleValue();

        // 振幅收敛: 近5日振幅 / 近20日振幅
        double range5 = 0, range20 = 0;
        double hi5 = 0, lo5 = Double.MAX_VALUE, hi20 = 0, lo20 = Double.MAX_VALUE;
        for (int i = n - 5; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi5) hi5 = h; if (l < lo5) lo5 = l;
        }
        for (int i = n - 20; i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi20) hi20 = h; if (l < lo20) lo20 = l;
        }
        range5 = hi5 > 0 ? (hi5 - lo5) / lo5 : 1;
        range20 = hi20 > 0 ? (hi20 - lo20) / lo20 : 1;
        double contraction = range20 > 0 ? 1 - range5 / range20 : 0;

        // 量能突破: 今日量 / 5日均量
        double volSum5 = 0;
        for (int i = n - 5; i < n; i++) volSum5 += bars.get(i).volume();
        double avgVol5 = volSum5 / 5;
        double volRatio = avgVol5 > 0 ? todayVol / avgVol5 : 1;

        // 方向
        double dir = yesterdayClose > 0 ? (todayClose - yesterdayClose) / yesterdayClose : 0;

        double score = clamp(contraction * 40)       // 振幅收敛 (0-40)
                     + clamp((volRatio - 1) * 20)     // 量能突破 (0-40)
                     + (dir > 0 ? 20 : dir > -0.01 ? 10 : 0);  // 方向 (0-20)

        // 艾古位置修正: 缩量盘整场景
        boolean isShrink = volRatio < 0.8;
        if (isShrink) {
            if (pricePos52w < 0.30) {
                // 低位缩量盘整 = 筑底, 加分
                score += 15;
            } else if (pricePos52w > 0.70) {
                // 高位缩量盘整 = 暗渡陈仓出货, 减分
                score -= 20;
            }
        }

        return clamp(score);
    }

    /**
     * 路线图阶段: 分类股票在庄运作五阶段中的位置。
     * <p>返回阶段分数: 0=出货/混沌, 20=吸筹, 40=试盘, 60=洗盘回踩, 80=主升浪。
     *
     * <p>艾古缩量底预检查修正:
     * 低位缩量(吸筹)之前必须经过充分放量下跌(恐慌释放),
     * 否则缩量可能是下跌中继而非筑底。
     */
    private static double roadmapStage(List<? extends KLineBar> bars, double pricePos52w) {
        int n = bars.size();
        double close = bars.get(n - 1).close().doubleValue();
        double close60d = bars.get(Math.max(0, n - 60)).close().doubleValue();

        // 250日高低
        double hi250 = 0, lo250 = Double.MAX_VALUE;
        for (int i = Math.max(0, n - 250); i < n; i++) {
            double h = bars.get(i).high().doubleValue();
            double l = bars.get(i).low().doubleValue();
            if (h > hi250) hi250 = h; if (l < lo250) lo250 = l;
        }
        double range250 = hi250 - lo250;
        double position = range250 > 0 ? (close - lo250) / range250 : 0.5;

        // 20日 vs 60日均量
        double vol20 = 0, vol60 = 0;
        for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
        for (int i = Math.max(0, n - 60); i < n; i++) vol60 += bars.get(i).volume();
        vol20 /= 20; vol60 /= Math.min(60, n);
        double volRatio = vol60 > 0 ? vol20 / vol60 : 1;

        // 60日涨跌
        double trend60d = close60d > 0 ? (close - close60d) / close60d : 0;

        // 吸筹预检查: 缩量底之前是否有充分放量下跌?
        boolean priorPanicSell = false;
        int checkStart = Math.max(0, n - 80);
        int checkEnd = Math.max(0, n - 20);
        if (checkEnd > checkStart && position < 0.30) {
            // 计算检查窗口(当前60日窗口之前)的日均量
            double avgVol = 0;
            for (int i = checkStart; i < checkEnd; i++) avgVol += bars.get(i).volume();
            avgVol /= (checkEnd - checkStart);
            // 检查是否有>1.2倍均量的阴线(放量下跌,放宽阈值避免漏判底部)
            for (int i = checkStart; i < checkEnd; i++) {
                if (bars.get(i).volume() > avgVol * 1.2
                        && bars.get(i).close().compareTo(bars.get(i).open()) < 0) {
                    priorPanicSell = true;
                    break;
                }
            }
        }

        // 分类
        if (position > 0.85 && volRatio > 1.2 && trend60d > 0.1) {
            return 80;  // 主升浪: 高位+放量+上涨
        }
        if (position > 0.70 && volRatio > 0.8 && trend60d < 0.05 && trend60d > -0.10) {
            return 60;  // 洗盘回踩: 中高位+量不萎缩太多+不涨不跌
        }
        if (position > 0.30 && volRatio > 1.0 && trend60d > 0.05) {
            return 40;  // 试盘拉升: 中位+放量+上涨
        }
        // 吸筹: 低位+缩量, 但需要验证缩量前经过充分放量下跌
        if (position < 0.30 && volRatio < 0.9) {
            if (priorPanicSell) {
                return 20;  // 真吸筹: 缩量前有恐慌释放
            } else {
                return 10;  // 可能是下跌中继: 缩量前无充分放量下跌
            }
        }
        if (position > 0.90 && volRatio > 1.5) {
            return 0;   // 出货: 极高位+巨量
        }
        return 10;  // 混沌/过渡
    }

    // ═══════════════════════════════════════════════════
    // 基础工具
    // ═══════════════════════════════════════════════════

    private record Fund(Double roe, Double eps, Double bps, Double grossMargin,
                         Double netMargin, Double debtRatio, Double currentRatio,
                         Double revenue, Double netProfit, Double totalEquity) {}

    private static Fund parseFund(String json) {
        try {
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            Double roe = dbl(o, "roe");
            Double eps = dbl(o, "eps");
            Double bps = dbl(o, "bps");
            Double grossMargin = dbl(o, "grossMargin");
            Double netMargin = dbl(o, "netMargin");
            Double debtRatio = dbl(o, "debtRatio");
            Double currentRatio = dbl(o, "currentRatio");
            Double revenue = dbl(o, "revenue");
            Double netProfit = dbl(o, "netProfit");
            Double totalEquity = dbl(o, "totalEquity");

            // 旧回填数据缺 bps/grossMargin/netMargin/debtRatio/currentRatio。
            // 不加推导 — 缺失=中性50，引入推导噪声比中性更危险。

            return new Fund(roe, eps, bps, grossMargin, netMargin,
                debtRatio, currentRatio, revenue, netProfit, totalEquity);
        } catch (Exception e) { return null; }
    }

    private static Double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return null;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return null; }
    }

    /** 规模强度: log10 归一化, [10M=0, 1T=100]。 */
    private static double scaleIntensity(double amount) {
        // 10M=7, 100M=8, 1B=9, 10B=10, 100B=11, 1T=12
        double log10 = Math.log10(Math.max(amount, 1e7));
        return clamp((log10 - 7) / 5 * 100);
    }

    /**
     * 供应消耗强度: 当前价附近有HVN，且缩量通过 = 空头已被消耗。
     * <p>对应艾古"阴消则阳现"——缩量通过历史高量区说明套牢盘/获利盘已被消化。
     */
    private static double calcSupplyExhaust(List<? extends KLineBar> bars,
                                              VolumeProfileEngine.VolumeProfile profile,
                                              double pricePos52w) {
        if (profile == null || !profile.isValid()) return 0;
        double currentPrice = profile.currentPrice();
        if (currentPrice <= 0) return 0;

        // 找当前价最近的上方HVN(套牢盘)和下方HVN(获利盘)
        double nearestHvnAbove = 0, nearestHvnBelow = 0;
        double hvnVolAbove = 0, hvnVolBelow = 0;

        for (var lvl : profile.levels()) {
            if (!lvl.isHVN()) continue;
            double mid = (lvl.priceBottom() + lvl.priceTop()) / 2;
            if (mid > currentPrice && (nearestHvnAbove == 0 || mid < nearestHvnAbove)) {
                nearestHvnAbove = mid;
                hvnVolAbove = lvl.volume();
            }
            if (mid < currentPrice && mid > nearestHvnBelow) {
                nearestHvnBelow = mid;
                hvnVolBelow = lvl.volume();
            }
        }

        double score = 0;

        // 检查是否已经缩量通过上方HVN(套牢盘耗尽)
        if (nearestHvnAbove > 0 && pricePos52w > 0.50) {
            double dist = (nearestHvnAbove - currentPrice) / currentPrice;
            if (dist < 0.03) { // 当前价在HVN 3%以内
                // 计算通过HVN时的量比
                int n = bars.size();
                double vol5 = 0;
                int volCount = 0;
                for (int i = n - 5; i < n; i++) {
                    vol5 += bars.get(i).volume();
                    volCount++;
                }
                double avgVol5 = volCount > 0 ? vol5 / volCount : 0;
                double vol20 = 0;
                for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
                double avgVol20 = vol20 / 20;

                double volRatio = avgVol20 > 0 ? avgVol5 / avgVol20 : 1;
                if (volRatio < 0.8) {
                    // 缩量通过HVN = 套牢盘已消耗
                    score = Math.max(score, 70 + (1 - volRatio) * 30);
                }
            }
        }

        // 检查下方HVN(获利盘)：当前价在HVN上方且远离
        if (nearestHvnBelow > 0 && pricePos52w < 0.50) {
            double dist = (currentPrice - nearestHvnBelow) / nearestHvnBelow;
            if (dist < 0.01 && dist > -0.01) { // 很近
                score = Math.max(score, 30); // 正在试探获利盘区
            }
        }

        return clamp(score);
    }

    private static double clamp(double v) {
        return Math.max(0, Math.min(100, v));
    }
}
