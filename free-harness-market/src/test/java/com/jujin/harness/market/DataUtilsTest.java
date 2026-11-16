package com.jujin.harness.market;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 量纲/参数归一单源（轮次 2 收口：688 特例与 code 提取此前散落）。 */
class DataUtilsTest {

    @Test
    void lotsFromSharesStar688NotConverted() {
        // 科创板新浪与库内同为股级——误 /100 会被 AnchorValidator 100 倍校验拒绝
        assertEquals(12345L, DataUtils.lotsFromShares("688001", 12345L));
    }

    @Test
    void lotsFromSharesMainBoardDivide100() {
        assertEquals(123L, DataUtils.lotsFromShares("000538", 12345L));
        assertEquals(123L, DataUtils.lotsFromShares("300001", 12345L));
    }

    @Test
    void codeArgNormalizes() {
        assertEquals("000538", DataUtils.codeArg(JsonUtils.parseObject("{\"code\":\"000538\"}")));
        assertEquals("000538", DataUtils.codeArg(JsonUtils.parseObject("{\"code\":\" 000538 \"}")));
    }

    @Test
    void codeArgRejectsMissingOrInvalid() {
        assertNull(DataUtils.codeArg(null));
        assertNull(DataUtils.codeArg(JsonUtils.parseObject("{}")));
        assertNull(DataUtils.codeArg(JsonUtils.parseObject("{\"code\":\"abc\"}")));
    }
}
