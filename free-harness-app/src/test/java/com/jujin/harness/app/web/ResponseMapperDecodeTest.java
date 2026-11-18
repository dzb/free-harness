package com.jujin.harness.app.web;

import com.jujin.harness.market.TickerNormalizer;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * F5（审计 2026-11-19）：{@code ResponseMapper.decode} 已删除——freeway 路由层
 * 对 path variable 解码一次并拒绝穿越段，应用侧二次解码会把
 * {@code %252e%252e}（双重编码）还原成 {@code ..}。
 *
 * <p>本测试钉住修复后的形状：调用点直接用 {@code pathVar}，二次编码形态
 * 不会被"洗回"合法值，应被 {@link TickerNormalizer} 白名单拒绝。
 */
class ResponseMapperDecodeTest {

    /** 双重编码的 ".." 不再被应用侧解码洗白——保持字面量，由白名单拒绝。 */
    @Test
    void doubleEncodingSurvivesAsLiteral() {
        // 客户端发送 %252e%252e%252f600519 —— freeway 路由解码一次后 pathVar
        // 交付的字面量（旧实现会再解码成 "../600519"，靠下游白名单兜底）
        String onceDecoded = java.net.URLDecoder.decode("%252e%252e%252f600519", StandardCharsets.UTF_8);
        assertEquals("%2e%2e%2f600519", onceDecoded, "freeway 单次解码的结果");
        // 现在应用不再二次解码：字面量进 TickerNormalizer 归一为空串（白名单拒绝）
        assertEquals("", TickerNormalizer.normalize(onceDecoded),
            "双重编码形态不得通过归一化白名单");
    }

    /** 普通股票代码经 freeway 单次解码后原样可用——删除 decode 无行为回归。 */
    @Test
    void plainCodeUnaffected() {
        String encoded = URLEncoder.encode("600519", StandardCharsets.UTF_8);
        String pathVarValue = java.net.URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        assertEquals("600519", pathVarValue);
        assertEquals("600519", TickerNormalizer.normalize(pathVarValue, null));
    }
}
