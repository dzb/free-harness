package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 截断与尾部替换字符清理 —— 2026-11-22 用户实机：抓央行页面正文末尾出现 `�`。
 *
 * <p>两个来源：(a) 服务端抓取返回的 markdown 自带坏字节；(b) 我们自己的
 * {@code substring(0, MAX_CHARS)} 按 UTF-16 char 切，切点落在代理对中间会留下孤立代理。
 */
class WebFetchTruncateTest {

    private static String repeat(String s, int n) {
        return s.repeat(n);
    }

    @Test
    void truncateNeverSplitsSurrogatePair() {
        // 构造让切点正好落在第 50000 个 char 处是 emoji 的高位代理
        String prefix = repeat("中", WebFetchService.MAX_CHARS - 1);
        String text = prefix + "🔺" + repeat("文", 100);

        String cut = WebFetchService.truncate(text);

        assertTrue(cut.contains("已截断"), "超长必须带截断标记: " + cut.length());
        String body = cut.substring(0, cut.indexOf("\n\n["));
        assertTrue(body.codePoints().noneMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF),
            "正文不得出现孤立代理（会渲染成 �）");
        assertFalse(Character.isHighSurrogate(body.charAt(body.length() - 1)),
            "末尾不得是孤立的高位代理");
    }

    @Test
    void truncateKeepsShortTextUntouched() {
        String s = "短文本，未超限。";
        assertSame(s, WebFetchService.truncate(s), "未超限必须原样返回（同一引用）");
    }

    @Test
    void truncateCutsByCodePointNotChar() {
        // 全 emoji：char 数是码点的 2 倍 —— 若按 char 切只会拿到 25000 个码点
        String text = repeat("🔺", WebFetchService.MAX_CHARS * 2);
        String cut = WebFetchService.truncate(text).split("\n\n\\[")[0];
        assertEquals(WebFetchService.MAX_CHARS, cut.codePointCount(0, cut.length()),
            "必须是 50000 个码点，不是 50000 个 char");
    }

    @Test
    void trailingReplacementIsStripped() {
        assertEquals("中国人民银行清算总中心",
            WebFetchService.stripTrailingReplacement("中国人民银行清算总中心�"));
        assertEquals("正文", WebFetchService.stripTrailingReplacement("正文���"));
        assertEquals("正文", WebFetchService.stripTrailingReplacement("正文� \n"));
    }

    @Test
    void internalReplacementIsPreserved() {
        // 中间的是真实解码损坏，不能悄悄抹掉——只有末尾的才剥
        assertEquals("前面�后面", WebFetchService.stripTrailingReplacement("前面�后面"));
        assertEquals("a�b", WebFetchService.stripTrailingReplacement("a�b�"));
    }

    @Test
    void cleanTextIsUntouched() {
        String s = "正常正文，没有任何替换字符。";
        assertSame(s, WebFetchService.stripTrailingReplacement(s));
        assertNull(WebFetchService.stripTrailingReplacement(null));
        assertEquals("", WebFetchService.stripTrailingReplacement(""));
    }
}
