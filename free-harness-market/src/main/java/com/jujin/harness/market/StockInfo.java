package com.jujin.harness.market;

import com.jujin.harness.market.service.DataService;
import com.jujin.harness.market.service.StockInfoEnricher;
import java.util.List;

/**
 * 股票完整参考数据 — 身份标识 + 分类元数据。
 *
 * <p>与 {@link GlobalQuote}（动态行情快照）和
 * {@code FinIndicator}（周期性财务指标）不同，StockInfo 描述的是股票的
 * <b>稳定参考数据</b>：在哪个交易所挂牌、属于什么板块、所属行业和概念板块。
 * 这些数据变化频率极低（名称变更、行业重新分类时才会变）。
 *
 * <h3>字段分层</h3>
 * <ul>
 *   <li><b>Tier 1（始终填充）</b>：identity, exchange, board, area
 *        — 来自 East Money 批量 API + 代码前缀推导
 *   <li><b>Tier 2（懒加载）</b>：industry, conceptTags
 *        — 来自 FuyaoClient，通过 {@link StockInfoEnricher#enrich} 填充，
 *        由 {@code DataService.enrichStockInfo} 或分析管线按需触发
 * </ul>
 *
 * <h3>与 StockIdentity 的关系</h3>
 * StockInfo 包含一个 StockIdentity（通过 {@link #identity()} 获取），
 * 因此 StockInfo 可以在任何接受 StockIdentity 的上下文中使用。
 */
public record StockInfo(
    /** 轻量级管线标识（code + name + market）。 */
    StockIdentity identity,

    /** 挂牌交易所。null 时从 code 自动推导。 */
    Exchange exchange,

    /** 交易板块。null 时从 code 自动推导。 */
    Board board,

    /** 地区板块（省份/直辖市），如"广东"、"北京"。A 股专用，US/HK 为空。 */
    String area,

    /** 申万/同花顺行业分类，如"白酒"、"电力设备"。懒加载，未加载时为 null。 */
    String industry,

    /** 概念板块标签，如["国企改革", "新能源"]。懒加载，未加载时为空列表。 */
    List<String> conceptTags
) {
    public StockInfo {
        if (identity == null)
            throw new IllegalArgumentException("identity required");
        if (exchange == null)
            exchange = Exchange.detect(identity.code());
        if (board == null)
            board = Board.detect(identity.code());
        if (area == null) area = "";
        if (industry == null) industry = "";
        if (conceptTags == null) conceptTags = List.of();
    }

    // ── 委托方法 — StockInfo 可在任何接受 StockIdentity 的地方使用 ──

    /** 股票代码（委托自 identity）。 */
    public String code() { return identity.code(); }

    /** 股票名称（委托自 identity）。 */
    public String name() { return identity.name(); }

    /** 所属市场（委托自 identity）。 */
    public Market market() { return identity.market(); }

    // ── 工厂方法 ──

    /**
     * 从核心字段创建 StockInfo（不含行业/概念）。
     * Tier 1 字段全部填充，Tier 2 字段（industry/conceptTags）留空待后续富化。
     */
    public static StockInfo fromIdentity(StockIdentity identity, String area) {
        return new StockInfo(identity, null, null, area, null, null);
    }

    /**
     * 创建 StockInfo 的富化副本 — 填充行业和概念标签。
     *
     * @return 新的 StockInfo，行业和概念标签已填充，其他字段不变
     */
    public StockInfo enrich(String industry, List<String> conceptTags) {
        return new StockInfo(identity, exchange, board, area, industry, conceptTags);
    }

    /** 是否已富化（行业数据已加载）。 */
    public boolean isEnriched() {
        return industry != null && !industry.isBlank();
    }
}
