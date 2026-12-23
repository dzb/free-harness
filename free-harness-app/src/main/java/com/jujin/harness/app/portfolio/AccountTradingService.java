package com.jujin.harness.app.portfolio;
import com.jujin.harness.diagnosis.DiagnosisResult.Decision;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Virtual portfolio with A-share transaction model — one portfolio per account.
 *
 * <p>Storage lives in {@link AccountStore} (SQLite): cash on the account row,
 * FIFO lots in portfolio_holdings, trades in portfolio_trades; each execute is one
 * transaction.
 *
 * <p><b>目标仓位语义（审计 2026-11-18 P0-3 重写）</b>：诊断的 {@code position()} 是
 * "该股建议仓位"（占组合总值的百分比），execute 把该股持仓调到目标权重——
 * <ul>
 *   <li>BUY/OVERWEIGHT：目标仓位 &gt; 当前 → 买入差额（整手取整、现金约束）；</li>
 *   <li>SELL：目标仓位被 clamp 到 0 → 清仓（此前 SELL 因 position=0 被误判
 *       "无操作"，卖出永不成交）；</li>
 *   <li>UNDERWEIGHT：减仓到目标（此前按"现金的 N%"卖——量纲错误）；</li>
 *   <li>HOLD：不交易。</li>
 * </ul>
 *
 * <p>A 股交易约束（此前全缺，审计 P0-3④）：<ul>
 *   <li>整手：主板买入 100 股取整（清仓允许零股）；科创板 688 买入 200 股起；</li>
 *   <li>T+1：当日买入不可卖（按当日成交记录核算）；</li>
 *   <li>涨跌停：板块感知 ±10%/±20%（创业板/科创板）/±30%（北交所）——
 *       买入在涨停价、卖出在跌停价被拒（前收取自本地 K 线 raw 口径）；</li>
 *   <li>现金非负：买入金额+费用严clamp到可用现金内；</li>
 *   <li>账户级锁：同一账户的 execute 串行（此前两次并发 execute 可双花现金）。</li>
 * </ul>
 *
 * <p>估值（审计 P0-3③）：state() 按市价估值（{@link QuoteMark} 提供，缺价回落
 * 成本价）；成本按股数加权（此前按 lot 数均摊，多批次持仓必错）。
 *
 * <p>Fees (A-shares):<ul>
 * <li>印花税 0.05% (sell only)
 * <li>佣金 0.025% (both sides, min 5元)
 * <li>过户费 0.001% (both sides)
 * </ul>
 */
public final class AccountTradingService {

    private static final Logger LOG = LoggerFactory.getLogger(AccountTradingService.class);

    private static final BigDecimal STAMP_DUTY = new BigDecimal("0.0005");   // 0.05% sell only
    private static final BigDecimal COMMISSION = new BigDecimal("0.00025");  // 0.025%
    private static final BigDecimal MIN_COMMISSION = new BigDecimal("5");    // min 5元
    private static final BigDecimal TRANSFER_FEE = new BigDecimal("0.00001"); // 0.001%

    private static final int BOARD_LOT = 100;
    private static final int STAR_MIN_BUY = 200;   // 科创板单笔申报 ≥200 股

    private final AccountStore accounts;
    private final KLineStore klineStore;
    /** 市价源（state 估值 + 目标仓位计算）——缺价回落成本价。 */
    private final QuoteMark quoteMark;

    /** 市价查询端口（测试可注入静态映射）。 */
    public interface QuoteMark {
        /** 该股当前市价；null/负 = 不可得（回落成本价）。 */
        BigDecimal priceOf(String code);
    }

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason, String researchDecision) {
        /** 兼容旧 9 参构造。 */
        public Trade(String date, String code, String name, Decision decision,
                     int position, BigDecimal price, int shares,
                     BigDecimal fee, String reason) {
            this(date, code, name, decision, position, price, shares, fee, reason, "");
        }
    }

    public record Holding(String code, String name, int shares, BigDecimal costBasis,
                          BigDecimal marketValue, String priceSource) {
        /** 兼容旧构造：没有市价估值时 marketValue 为 null。 */
        public Holding(String code, String name, int shares, BigDecimal costBasis) {
            this(code, name, shares, costBasis, null, null);
        }

        /** 兼容只有市值、还没有估值来源的调用/测试。 */
        public Holding(String code, String name, int shares, BigDecimal costBasis,
                       BigDecimal marketValue) {
            this(code, name, shares, costBasis, marketValue, null);
        }
    }

    public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                  BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}

    @Inject
    public AccountTradingService(AccountStore accounts, KLineStore klineStore,
                            com.jujin.harness.market.service.QuoteService quotes) {
        this.accounts = accounts;
        this.klineStore = klineStore;
        // 市价源 = QuoteService 统一门面（腾讯→新浪回退）；失败回落成本价
        this.quoteMark = code -> {
            try {
                var q = quotes.snapshot(code);
                return q != null ? q.curPrice() : null;
            } catch (Exception e) {
                LOG.debug("Portfolio 市价获取失败 {}（回落成本价）: {}", code, e.getMessage());
                return null;
            }
        };
    }

    /** 测试构造：静态市价映射。 */
    public AccountTradingService(AccountStore accounts, KLineStore klineStore, QuoteMark quoteMark) {
        this.accounts = accounts;
        this.klineStore = klineStore;
        this.quoteMark = quoteMark;
    }

    /** Execute a diagnosis result as a trade on the given account. */
    public Trade execute(String accountId, DiagnosisResult result, BigDecimal currentPrice,
                         Market market) {
        if (result == null || currentPrice == null || currentPrice.signum() <= 0) return null;
        if (result.decision() == null) return null;
        if (result.decision() == Decision.HOLD || result.position() == null) return null;
        String code = result.ticker();
        if (code == null || code.isBlank()) return null;
        // 目标仓位语义（A10）：SELL 永远清仓（忽略 position 字段），其它档位限制在 0..100%。
        BigDecimal targetPct = result.decision() == Decision.SELL
            ? BigDecimal.ZERO
            : result.position().max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        int positionPct = targetPct.setScale(0, RoundingMode.HALF_UP).intValue();
        String aid = normalizeAccount(accountId);
        return accounts.withAccountLock(aid,
            () -> executeLocked(aid, code, result, currentPrice, targetPct, positionPct));
    }

    private Trade executeLocked(String accountId, String code, DiagnosisResult result,
                                BigDecimal currentPrice, BigDecimal targetPct, int positionPct) {
        if (accounts.account(accountId) == null)
            throw new IllegalArgumentException("账户不存在: " + accountId);

        BigDecimal cash = accounts.cashOf(accountId);
        List<AccountStore.Lot> allLots = accounts.holdings(accountId);
        List<AccountStore.Lot> codeLots = allLots.stream()
            .filter(l -> l.code().equals(code)).toList();
        BigDecimal heldValue = codeLots.stream()
            .mapToLong(AccountStore.Lot::shares).sum() > 0
            ? currentPrice.multiply(BigDecimal.valueOf(sharesOf(codeLots)))
            : BigDecimal.ZERO;
        BigDecimal totalValue = cash.add(markValue(allLots, code, currentPrice));

        // 目标权重差额（股数）
        BigDecimal targetValue = totalValue.multiply(targetPct)
            .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        BigDecimal deltaValue = targetValue.subtract(heldValue);
        BigDecimal rawDec = deltaValue.divide(currentPrice, 0, RoundingMode.DOWN);
        if (rawDec.abs().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0) {
            LOG.warn("Portfolio[{}]: {} 目标股数超出系统上限，拒绝成交 ({})",
                accountId, code, rawDec);
            return null;
        }
        int rawShares = rawDec.intValue();

        Trade trade;
        if (rawShares > 0) {
            int shares = clampBuy(code, rawShares, currentPrice, cash);
            if (shares <= 0) {
                LOG.info("Portfolio[{}]: {} 买入不可成交（整手/现金/涨跌停约束）",
                    accountId, code);
                return null;
            }
            BigDecimal fee = computeFee(currentPrice, shares, Decision.BUY);
            BigDecimal cost = currentPrice.multiply(BigDecimal.valueOf(shares)).add(fee);
            BigDecimal newCash = cash.subtract(cost);
            if (newCash.signum() < 0) {
                LOG.warn("Portfolio[{}]: {} 买入现金校验失败（cost={} cash={}）",
                    accountId, code, cost, cash);
                return null;
            }
            var lotsAfter = withLot(codeLots,
                new AccountStore.Lot(0, code, result.tickerName(), shares, currentPrice));
            trade = new Trade(TimeUtils.nowCn().toString(), code, result.tickerName(),
                Decision.BUY, positionPct, currentPrice, shares, fee, result.reasoning(),
                result.decision().name());
            recordTx(accountId, trade, lotsAfter, allLots, newCash);
            LOG.info("Portfolio[{}]: BUY {} {}股 @{} 目标仓位{}% 费用={} 余额={}",
                accountId, code, shares, currentPrice, targetPct, fee,
                newCash.setScale(0, RoundingMode.HALF_UP));
        } else if (rawShares < 0) {
            int shares = clampSell(code, -rawShares, codeLots, accountId, currentPrice);
            if (shares <= 0) {
                LOG.info("Portfolio[{}]: {} 卖出不可成交（无持仓/T+1/跌停约束）",
                    accountId, code);
                return null;
            }
            BigDecimal fee = computeFee(currentPrice, shares, Decision.SELL);
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(shares))
                .subtract(fee);
            if (proceeds.signum() < 0) {
                LOG.warn("Portfolio[{}]: {} 卖出净额小于 0，拒绝成交（amount={} fee={}）",
                    accountId, code,
                    currentPrice.multiply(BigDecimal.valueOf(shares)), fee);
                return null;
            }
            BigDecimal newCash = cash.add(proceeds);
            var lotsAfter = reduceFifo(new ArrayList<>(codeLots), shares);
            trade = new Trade(TimeUtils.nowCn().toString(), code, result.tickerName(),
                Decision.SELL, positionPct, currentPrice, shares, fee, result.reasoning(),
                result.decision().name());
            recordTx(accountId, trade, lotsAfter, allLots, newCash);
            LOG.info("Portfolio[{}]: SELL {} {}股 @{} 目标仓位{}% 费用={} 余额={}",
                accountId, code, shares, currentPrice, targetPct, fee,
                newCash.setScale(0, RoundingMode.HALF_UP));
        } else {
            return null;   // 已在目标仓位，无操作
        }
        return trade;
    }

    /** Portfolio state for the account (latest {@code tradeLimit} trades) — 市价估值。 */
    public PortfolioState state(String accountId, int tradeLimit) {
        String aid = normalizeAccount(accountId);
        return accounts.withAccountLock(aid, () -> stateLocked(aid, tradeLimit));
    }

    private PortfolioState stateLocked(String accountId, int tradeLimit) {
        var acct = accounts.account(accountId);
        if (acct == null) throw new IllegalArgumentException("账户不存在: " + accountId);
        BigDecimal initial = acct.initialCash();
        BigDecimal cash = accounts.cashOf(accountId);
        var byCode = new LinkedHashMap<String, List<AccountStore.Lot>>();
        for (AccountStore.Lot lot : accounts.holdings(accountId))
            byCode.computeIfAbsent(lot.code(), k -> new ArrayList<>()).add(lot);

        BigDecimal holdingsValue = BigDecimal.ZERO;
        var flat = new ArrayList<Holding>();
        for (var entry : byCode.entrySet()) {
            int totalShares = sharesOf(entry.getValue());
            // 市价优先（QuoteMark），缺价回落股数加权成本（审计 P0-3③：此前按成本
            // 估值——未实现盈亏永远不随股价变化；且 avgCost 按 lot 数均摊，多批次必错）
            BigDecimal mark = quoteMark.priceOf(entry.getKey());
            BigDecimal weightedCost = entry.getValue().stream()
                .map(l -> l.costBasis().multiply(BigDecimal.valueOf(l.shares())))
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(Math.max(totalShares, 1)), 2, RoundingMode.HALF_UP);
            boolean hasQuote = mark != null && mark.signum() > 0;
            BigDecimal price = hasQuote ? mark : weightedCost;
            BigDecimal marketValue = price.multiply(BigDecimal.valueOf(totalShares));
            holdingsValue = holdingsValue.add(marketValue);
            flat.add(new Holding(entry.getKey(), entry.getValue().get(0).name(),
                totalShares, weightedCost, marketValue, hasQuote ? "quote" : "cost"));
        }
        BigDecimal totalValue = cash.add(holdingsValue);
        BigDecimal pnl = totalValue.subtract(initial);
        double pnlPct = initial.signum() != 0
            ? pnl.divide(initial, 4, RoundingMode.HALF_UP).doubleValue() * 100 : 0;

        List<Trade> trades = accounts.trades(accountId, tradeLimit).stream()
            .map(t -> new Trade(t.date(), t.code(), t.name(),
                Decision.valueOf(t.decision()), t.position(), t.price(),
                t.shares(), t.fee(), t.reason(), t.researchDecision()))
            .toList();
        return new PortfolioState(cash, trades, flat, totalValue, pnl, pnlPct);
    }

    // ── 约束 ─────────────────────────────────────────────

    /** 买入股数：整手取整 + 科创板最低 200 + 现金严约束 + 涨停拒买。 */
    private int clampBuy(String code, int rawShares, BigDecimal price, BigDecimal cash) {
        if (atLimit(code, price, true)) return 0;
        int shares = isStar(code)
            ? Math.max(rawShares, 0)                      // 科创板以 1 股递增
            : (rawShares / BOARD_LOT) * BOARD_LOT;        // 主板/创业板整手
        // 现金约束：amount×(1+佣金+过户) + 最低佣金 ≤ cash（保守近似）
        BigDecimal denom = BigDecimal.ONE.add(COMMISSION).add(TRANSFER_FEE);
        BigDecimal maxAmount = cash.subtract(MIN_COMMISSION).divide(denom, 0, RoundingMode.DOWN);
        BigDecimal affordableDec = maxAmount.divide(price, 0, RoundingMode.DOWN);
        int affordable = affordableDec.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0
            ? Integer.MAX_VALUE : Math.max(0, affordableDec.intValue());
        shares = Math.min(shares, isStar(code) ? affordable
            : (affordable / BOARD_LOT) * BOARD_LOT);
        // A10：科创板最低 200 必须在现金约束之后再次校验（此前现金把 199 放行）。
        if (isStar(code) && shares < STAR_MIN_BUY) return 0;
        return shares;
    }

    /** 卖出股数：持仓上限 + T+1（当日买入不可卖）+ 整手（清仓允许零股）+ 跌停拒卖。 */
    private int clampSell(String code, int rawShares, List<AccountStore.Lot> codeLots,
                          String accountId, BigDecimal price) {
        if (atLimit(code, price, false)) return 0;
        int totalShares = sharesOf(codeLots);
        if (totalShares == 0) return 0;
        int shares = Math.min(rawShares, totalShares);
        // T+1：当日该股买入的股数不可卖（按当日成交记录核算，无需 lot 日期字段）
        String today = TimeUtils.nowCn().toString();
        int boughtToday = accounts.tradesOn(accountId, today).stream()
            .filter(t -> code.equals(t.code()))
            .filter(t -> "BUY".equals(t.decision()) || "OVERWEIGHT".equals(t.decision()))
            .mapToInt(AccountStore.TradeRow::shares).sum();
        int sellable = Math.max(0, totalShares - boughtToday);
        shares = Math.min(shares, sellable);
        // 整手：非全仓卖出取整手；全部清仓允许零股
        if (shares < totalShares) shares = (shares / BOARD_LOT) * BOARD_LOT;
        return shares;
    }

    private boolean isStar(String code) {
        return code != null && (code.startsWith("688") || code.startsWith("689"));
    }

    /** 板块涨跌停（与 backtest.DefaultBroker 同口径；ST ±5% 需名称信息，未处理）。 */
    private static double limitPct(String code) {
        if (code == null || code.length() != 6) return 0.10;
        if (code.startsWith("688") || code.startsWith("689")
            || code.startsWith("300") || code.startsWith("301") || code.startsWith("302"))
            return 0.20;
        if (code.startsWith("43") || code.startsWith("83") || code.startsWith("87")
            || code.startsWith("88") || code.startsWith("920")) return 0.30;
        return 0.10;
    }

    /** 当前价是否已到涨停（买）/跌停（卖）——前收取本地 K 线 raw 口径。 */
    private boolean atLimit(String code, BigDecimal price, boolean limitUp) {
        try {
            LocalDate today = TimeUtils.nowCn();
            var bars = klineStore.query(code, Market.CN, today.minusDays(14), today,
                KLineStore.ADJUST_NONE);
            var prev = bars.stream()
                .filter(b -> b.date().isBefore(today))
                .reduce((a, b) -> b)   // 最新一根
                .map(b -> b.close());
            if (prev.isEmpty() || prev.get().signum() <= 0) return false;
            double pct = limitPct(code);
            double limit = limitUp
                ? Math.round(prev.get().doubleValue() * (1 + pct) * 100) / 100.0
                : Math.round(prev.get().doubleValue() * (1 - pct) * 100) / 100.0;
            return limitUp ? price.doubleValue() >= limit - 0.001
                : price.doubleValue() <= limit + 0.001;
        } catch (Exception e) {
            LOG.debug("涨跌停检查失败 {}（放行）: {}", code, e.getMessage());
            return false;   // 数据缺失 fail-open（宁放过不误杀——与回测 Broker 保守方向相反，此处是真实账户，数据缺失多为非交易时段）
        }
    }

    // ── 辅助 ─────────────────────────────────────────────

    private static String normalizeAccount(String accountId) {
        if (accountId == null) return AccountStore.DEFAULT_ID;
        String s = accountId.strip();
        return s.isEmpty() ? AccountStore.DEFAULT_ID : s;
    }

    private static int sharesOf(List<AccountStore.Lot> lots) {
        return lots.stream().mapToInt(AccountStore.Lot::shares).sum();
    }

    /** 组合估值：除 tradedCode 用 tradedPrice 外，其余持仓按 QuoteMark 市价（缺价回落成本）。 */
    private BigDecimal markValue(List<AccountStore.Lot> allLots, String tradedCode,
                                 BigDecimal tradedPrice) {
        var byCode = new LinkedHashMap<String, List<AccountStore.Lot>>();
        for (AccountStore.Lot lot : allLots)
            byCode.computeIfAbsent(lot.code(), k -> new ArrayList<>()).add(lot);
        BigDecimal value = BigDecimal.ZERO;
        for (var entry : byCode.entrySet()) {
            BigDecimal price;
            if (entry.getKey().equals(tradedCode)) {
                price = tradedPrice;
            } else {
                BigDecimal mark = quoteMark.priceOf(entry.getKey());
                int shares = sharesOf(entry.getValue());
                BigDecimal weightedCost = entry.getValue().stream()
                    .map(l -> l.costBasis().multiply(BigDecimal.valueOf(l.shares())))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .divide(BigDecimal.valueOf(Math.max(shares, 1)), 2, RoundingMode.HALF_UP);
                price = mark != null && mark.signum() > 0 ? mark : weightedCost;
            }
            value = value.add(price.multiply(BigDecimal.valueOf(sharesOf(entry.getValue()))));
        }
        return value;
    }

    /** codeLots + 追加一笔新 lot（其余持仓保持原序）。 */
    private static List<AccountStore.Lot> withLot(List<AccountStore.Lot> codeLots,
                                                  AccountStore.Lot added) {
        var all = new ArrayList<>(codeLots);
        all.add(added);
        return all;
    }

    /** FIFO 减仓：吃满 lot 删除，末 lot 削减（id 保持）。 */
    private static List<AccountStore.Lot> reduceFifo(List<AccountStore.Lot> codeLots,
                                                     int shares) {
        int remaining = shares;
        var it = codeLots.iterator();
        while (it.hasNext() && remaining > 0) {
            var lot = it.next();
            if (lot.shares() <= remaining) {
                remaining -= lot.shares();
                it.remove();
            } else {
                codeLots.set(0, new AccountStore.Lot(lot.id(), lot.code(), lot.name(),
                    lot.shares() - remaining, lot.costBasis()));
                remaining = 0;
            }
        }
        return codeLots;
    }

    /** 用 lotsAfter 替换 code 的全部 lot，与其余持仓合并落库（单事务）。 */
    private void recordTx(String accountId, Trade trade, List<AccountStore.Lot> lotsAfter,
                          List<AccountStore.Lot> allLots, BigDecimal newCash) {
        var others = allLots.stream()
            .filter(l -> !l.code().equals(trade.code())).toList();
        var merged = new ArrayList<>(lotsAfter);
        merged.addAll(others);
        accounts.recordTradeTx(accountId,
            new AccountStore.TradeRow(trade.date(), trade.code(), trade.name(),
                trade.decision().name(), trade.position(), trade.price(),
                trade.shares(), trade.fee(), trade.reason(), trade.researchDecision()),
            merged, newCash);
    }

    // ── Fees ─────────────────────────────────────────────

    private BigDecimal computeFee(BigDecimal price, int shares, Decision dec) {
        BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
        BigDecimal commission = amount.multiply(COMMISSION).setScale(2, RoundingMode.HALF_UP);
        if (commission.compareTo(MIN_COMMISSION) < 0) commission = MIN_COMMISSION;
        BigDecimal transfer = amount.multiply(TRANSFER_FEE).setScale(2, RoundingMode.HALF_UP);
        BigDecimal stamp = (dec == Decision.SELL || dec == Decision.UNDERWEIGHT)
            ? amount.multiply(STAMP_DUTY).setScale(2, RoundingMode.HALF_UP)
            : BigDecimal.ZERO;
        return commission.add(transfer).add(stamp);
    }
}
