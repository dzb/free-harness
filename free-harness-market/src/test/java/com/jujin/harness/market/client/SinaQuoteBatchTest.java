package com.jujin.harness.market.client;

import com.jujin.harness.market.StockQuote;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 新浪**真批量**解析与分批（纯函数，不触网）。
 *
 * <p>2026-11-21 实测 {@code hq.sinajs.cn/list=sh600519,sz000333,sh601318} 返回多行
 * {@code var hq_str_<sym>="...";}；这里固定样例覆盖多行/停牌/缺失/分批边界。
 */
class SinaQuoteBatchTest {

    private static String csv(String name, String open, String lastClose, String price,
                              String high, String low, String shares, String amount) {
        var f = new java.util.ArrayList<String>();
        f.add(name);
        f.add(open); f.add(lastClose); f.add(price); f.add(high); f.add(low);
        f.add("0"); f.add("0");                 // 买一/卖一
        f.add(shares); f.add(amount);
        for (int i = 0; i < 20; i++) f.add("0");   // 五档买卖量价
        f.add("2026-11-21"); f.add("15:00:00"); f.add("00");
        return String.join(",", f);
    }

    // ── 分批边界 ────────────────────────────────────────────

    @Test
    void chunksBoundaryFiftyAndFiftyOne() {
        var c50 = new java.util.ArrayList<String>();
        var c51 = new java.util.ArrayList<String>();
        for (int i = 0; i < 51; i++) {
            String code = String.format("%06d", 600000 + i);
            if (i < 50) c50.add(code);
            c51.add(code);
        }

        var b50 = SinaQuoteClient.chunks(c50, SinaQuoteClient.BATCH_SIZE);
        assertEquals(1, b50.size(), "50 只 = 一批");
        assertEquals(50, b50.get(0).size());

        var b51 = SinaQuoteClient.chunks(c51, SinaQuoteClient.BATCH_SIZE);
        assertEquals(2, b51.size(), "51 只 = 两批（第二批 1 只）");
        assertEquals(50, b51.get(0).size());
        assertEquals(1, b51.get(1).size());

        assertTrue(SinaQuoteClient.chunks(List.of(), 50).isEmpty());
        assertTrue(SinaQuoteClient.chunks(List.of("600519"), 50).get(0).size() == 1);
    }

    /** 每批请求都必须对应自己的代码子集（分批拼接不会跨批串味）。 */
    @Test
    void chunksPreserveOrderAndContent() {
        var codes = new java.util.ArrayList<String>();
        for (int i = 0; i < 51; i++) codes.add(String.format("%06d", 600000 + i));
        var batches = SinaQuoteClient.chunks(codes, 50);
        assertEquals(codes.subList(0, 50), batches.get(0));
        assertEquals(codes.subList(50, 51), batches.get(1));
    }

    // ── 多行解析 ────────────────────────────────────────────

    @Test
    void parseBatchSplitsMultipleLines() {
        String body = "var hq_str_sh600519=\"" + csv("贵州茅台", "1700.00", "1690.00", "1680.00",
            "1710.00", "1670.00", "6722940", "11300000000") + "\";\n"
            + "var hq_str_sz000333=\"" + csv("美的集团", "70.00", "69.50", "70.20",
            "71.00", "69.00", "1234500", "86600000") + "\";\n";

        Map<String, StockQuote> out = SinaQuoteClient.parseBatch(
            List.of("600519", "000333"), body);

        assertEquals(2, out.size());
        var mt = out.get("600519");
        assertEquals("贵州茅台", mt.name());
        assertEquals(0, new java.math.BigDecimal("1680.00").compareTo(mt.curPrice()));
        assertEquals(67229L, mt.volume(), "新浪成交量是股 → 换算手（600519 不用 688 规则）");
        assertEquals("sina", mt.source());
        assertEquals(0, new java.math.BigDecimal("70.20").compareTo(out.get("000333").curPrice()));
    }

    @Test
    void parseBatchSuspendedUsesLastCloseAndMarks() {
        // 停牌：现价 0、量额 0 → 回落昨收并标注（"拿不到"比"错价"更误导）
        String body = "var hq_str_sh600519=\"" + csv("贵州茅台", "0", "1690.00", "0",
            "0", "0", "0", "0") + "\";\n";

        var q = SinaQuoteClient.parseBatch(List.of("600519"), body).get("600519");

        assertNotNull(q);
        assertEquals(0, new java.math.BigDecimal("1690.00").compareTo(q.curPrice()));
        assertEquals(0L, q.volume());
        assertEquals("sina(停牌,昨收)", q.source());
    }

    @Test
    void parseBatchSkipsMissingOrMalformedSymbols() {
        String body = "var hq_str_sh600519=\"" + csv("贵州茅台", "1700.00", "1690.00", "1680.00",
            "1710.00", "1670.00", "1000", "100000") + "\";\n";

        var out = SinaQuoteClient.parseBatch(List.of("600519", "000001"), body);

        assertTrue(out.containsKey("600519"));
        assertFalse(out.containsKey("000001"), "响应里没有的代码不进结果，交给下一路兜底");
        assertTrue(SinaQuoteClient.parseBatch(List.of("600519"), "").isEmpty());
        assertTrue(SinaQuoteClient.parseBatch(List.of("600519"), null).isEmpty());
    }
}
