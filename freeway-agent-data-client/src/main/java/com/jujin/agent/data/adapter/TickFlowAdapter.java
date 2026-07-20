package com.jujin.agent.data.adapter;

import com.jujin.agent.data.DataUtils;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TickFlowClient;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * TickFlow 数据适配器 — 作为 DataFeed 源链中的高优先级后备。
 *
 * <p>支持: 日K线(免费层)、实时行情(免费层)、标的信息(免费层)。
 * 财务数据需要付费 API Key，当前 Key 无权限。
 *
 * <p>优先级设置: 中高(7)，高于 mootdx/sina/yahoo 但低于本地缓存。
 */
public final class TickFlowAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowAdapter.class);

    /** 是否启用 — 无API Key时静默跳过 */
    private boolean enabled;

    private final TickFlowClient client;

    @Inject
    public TickFlowAdapter(TickFlowClient client) {
        this.client = client;
        this.enabled = client.hasApiKey() || true; // 免费层不依赖 key
    }

    @Override public String name() { return "tickflow"; }
    @Override public Set<DataTopic> topics() {
        return Set.of(DataTopic.KLINE_DAILY, DataTopic.QUOTE);
    }
    @Override public Set<Market> markets() {
        return Set.of(Market.CN, Market.US, Market.HK);
    }
    @Override public boolean isEnabled() { return enabled; }
    @Override public void setEnabled(boolean e) { this.enabled = e; }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        var symbol = toSymbol(code, market);
        return switch (topic) {
            case KLINE_DAILY -> fetchKlines(symbol, code);
            case QUOTE -> fetchQuote(symbol, code);
            default -> List.of();
        };
    }

    // ── K线 ──

    private List<DataItem> fetchKlines(String symbol, String code) {
        try {
            var bars = client.klines(symbol, 120);
            if (bars.isEmpty()) return List.of();
            var content = DataUtils.formatKlineBars(bars, "日K线", "TickFlow", 60);
            return List.of(new DataItem(DataCategory.MARKET, "kline", "tickflow", 7,
                Instant.now(), code, content));
        } catch (Exception e) {
            LOG.warn("TickFlow K-line failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    // ── 实时行情 ──

    private List<DataItem> fetchQuote(String symbol, String code) {
        try {
            var quote = client.quote(symbol);
            if (quote == null) return List.of();
            var content = String.format(
                "TickFlow 实时行情 %s: 最新 %.2f 开盘 %.2f 最高 %.2f 最低 %.2f 昨收 %.2f",
                code,
                dbl(quote, "last_price"), dbl(quote, "open"),
                dbl(quote, "high"), dbl(quote, "low"), dbl(quote, "prev_close"));
            return List.of(new DataItem(DataCategory.MARKET, "quote", "tickflow", 7,
                Instant.now(), code, content));
        } catch (Exception e) {
            LOG.warn("TickFlow quote failed for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    // ── 工具 ──

    /** 将 StockIdentity code + market 转为 TickFlow symbol 格式。 */
    private static String toSymbol(String code, Market market) {
        return switch (market) {
            case CN -> {
                // 600519 → 600519.SH, 000001 → 000001.SZ, 300750 → 300750.SZ
                if (code.startsWith("6") || code.startsWith("9")) yield code + ".SH";
                else if (code.startsWith("0") || code.startsWith("3")) yield code + ".SZ";
                else if (code.startsWith("8") || code.startsWith("4")) yield code + ".BJ";
                else yield code;
            }
            case US -> code + ".US";
            case HK -> code + ".HK";
        };
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        try { return o.getDouble(k); } catch (Exception e) { return 0; }
    }
}
