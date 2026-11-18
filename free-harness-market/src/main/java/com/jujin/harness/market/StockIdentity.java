package com.jujin.harness.market;
import com.jujin.harness.market.service.StockInfoIndex;

/**
 * 轻量级股票管线标识 — 取代 {@code (String code, Market market)} 参数对。
 *
 * <p>StockIdentity 是系统的"股票指针"，携带最低限度的身份信息穿越 DAG 管道、
 * 服务层、数据层。只包含三个不可变字段：代码、名称、市场。
 *
 * <p>用途：
 * <ul>
 *   <li>替代所有 {@code (String code, Market market)} 方法签名
 *   <li>作为 FlowContext 中的单一 key（取代 DiagnosisKeys.CODE + DiagnosisKeys.MARKET + DiagnosisKeys.NAME）
 *   <li>作为 Map/Set 的键（equals 基于 code + market）
 * </ul>
 *
 * <p>与 {@link StockInfo} 的关系：StockIdentity 是轻量指针，StockInfo 是完整参考数据。
 * 通过 {@code StockInfoIndex.get(identity.code())} 查表获取 StockInfo。
 */
public record StockIdentity(String code, String name, Market market) {

    public StockIdentity {
        if (code == null || code.isBlank())
            throw new IllegalArgumentException("code required");
        if (market == null)
            throw new IllegalArgumentException("market required");
        if (name == null) name = code; // 名称未知时用代码占位
    }

    /** 快捷工厂 — 名称未知时用代码占位，后续通过 StockInfoIndex 补全。 */
    public static StockIdentity of(String code, Market market) {
        return new StockIdentity(code, code, market);
    }

    /** 完整工厂。 */
    public static StockIdentity of(String code, String name, Market market) {
        return new StockIdentity(code, name, market);
    }
}
