package com.jujin.harness.infra.web;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * web_fetch 编码判定 — header → BOM → meta → 默认 UTF-8，最后 GB18030 启发式兜底。
 *
 * <p>2026-11-21 实机：新浪财经页（{@code sh688825}）响应头只有 {@code text/html}（无 charset），
 * 页面实际 GBK → 按 UTF-8 解出 {@code ���o5�...}。本测试不触网，全部用字节数组构造。
 */
class WebFetchServiceCharsetTest {

    private static final Charset GBK = Charset.forName("GBK");
    private static final String TITLE = "长鑫科技(688825)股票股价,行情,新闻,财报数据_新浪财经_新浪网";

    private static byte[] gbkPage(String meta) {
        String html = "<html><head>" + (meta == null ? "" : meta) + "<title>" + TITLE
            + "</title></head><body><p>" + TITLE + "</p></body></html>";
        return html.getBytes(GBK);
    }

    @Test
    void headerCharsetWins() {
        byte[] raw = gbkPage(null);
        var d = WebFetchService.decodeText(raw, "text/html; charset=gbk");
        assertEquals("header", d.source());
        assertEquals("GBK", d.charset());
        assertTrue(d.text().contains(TITLE), d.text());
        assertEquals(0, WebFetchService.replacementCount(d.text()));
    }

    @Test
    void metaCharsetWithGb2312IsUsed() {
        byte[] raw = gbkPage("<meta charset=\"gb2312\">");
        var d = WebFetchService.decodeText(raw, "text/html");
        assertEquals("meta", d.source());
        assertTrue(d.text().contains(TITLE), "meta 声明的 gb2312 必须生效: " + d.text());
        assertEquals(0, WebFetchService.replacementCount(d.text()));
    }

    @Test
    void metaHttpEquivFormIsUsed() {
        byte[] raw = gbkPage(
            "<meta http-equiv=\"Content-Type\" content=\"text/html; charset=gb2312\">");
        var d = WebFetchService.decodeText(raw, "text/html");
        assertEquals("meta", d.source());
        assertTrue(d.text().contains(TITLE), d.text());
    }

    @Test
    void noDeclarationGbkPageIsRescuedByHeuristic() {
        // 新浪这个 case：无头声明、无 meta、实际 GBK
        byte[] raw = gbkPage(null);
        var d = WebFetchService.decodeText(raw, "text/html");

        assertEquals("heuristic-redecode", d.source(), "必须触发 GB18030 重解");
        assertEquals("GB18030", d.charset());
        assertTrue(d.text().contains(TITLE), "重解后标题必须正确: " + d.text());
        assertEquals(0, WebFetchService.replacementCount(d.text()));
    }

    @Test
    void normalUtf8PageIsNotRedecoded() {
        String html = "<html><head><title>" + TITLE + "</title></head><body>"
            + "<p>中文正文，正常 UTF-8 页面。</p></body></html>";
        byte[] raw = html.getBytes(StandardCharsets.UTF_8);

        var d = WebFetchService.decodeText(raw, "text/html");

        assertEquals("fallback-utf8", d.source(), "UTF-8 正常页不得被 GB18030 重解");
        assertEquals("UTF-8", d.charset());
        assertEquals(html, d.text(), "内容必须逐字节一致");
        assertEquals(0, WebFetchService.replacementCount(d.text()));
    }

    @Test
    void pureAsciiIsUnaffected() {
        byte[] raw = "<html><body>hello world</body></html>".getBytes(StandardCharsets.US_ASCII);
        var d = WebFetchService.decodeText(raw, "text/html");
        assertEquals("fallback-utf8", d.source());
        assertEquals("<html><body>hello world</body></html>", d.text());
    }

    @Test
    void utf8BomWinsOverMetaAndIsStripped() {
        byte[] body = ("<html><head><meta charset=\"gbk\"><title>" + TITLE
            + "</title></head><body>" + TITLE + "</body></html>").getBytes(StandardCharsets.UTF_8);
        byte[] raw = new byte[body.length + 3];
        raw[0] = (byte) 0xEF; raw[1] = (byte) 0xBB; raw[2] = (byte) 0xBF;
        System.arraycopy(body, 0, raw, 3, body.length);

        var d = WebFetchService.decodeText(raw, "text/html");

        assertEquals("bom", d.source(), "BOM 优先于 meta 声明");
        assertTrue(d.text().startsWith("<html>"), "BOM 字节必须剥掉（不能留下 U+FEFF）: "
            + d.text().substring(0, Math.min(20, d.text().length())));
        assertTrue(d.text().contains(TITLE));
    }

    // ── gzip：部分站点无视 Accept-Encoding 一律回压缩（2026-11-22 mem.gov.cn 实测）──

    private static byte[] gzip(byte[] data) throws Exception {
        var out = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    @Test
    void gzipBodyWithHeaderIsDecompressedBeforeDecoding() throws Exception {
        byte[] gz = gzip(gbkPage("<meta charset=\"gb2312\">"));

        var body = WebFetchService.maybeDecompress(gz, "gzip");
        assertTrue(body.decompressed(), "Content-Encoding: gzip → 必须解压");

        var d = WebFetchService.decodeText(body.data(), "text/html");
        assertEquals("meta", d.source());
        assertTrue(d.text().contains(TITLE), "解压后再按 meta 解码: " + d.text());
        assertEquals(0, WebFetchService.replacementCount(d.text()));
    }

    @Test
    void gzipBodyWithoutHeaderIsDetectedByMagic() throws Exception {
        byte[] gz = gzip(gbkPage("<meta charset=\"gb2312\">"));

        var body = WebFetchService.maybeDecompress(gz, "");   // 站点连 Content-Encoding 都不给
        assertTrue(body.decompressed(), "无头 → 按 1f 8b 魔数兜底解压");
        assertTrue(body.encoding().contains("by-magic"), body.encoding());
        assertTrue(new String(body.data(), GBK).contains(TITLE));
    }

    @Test
    void corruptedGzipKeepsRawBytesAndDoesNotThrow() throws Exception {
        byte[] gz = gzip(gbkPage(null));
        byte[] truncated = new byte[gz.length / 2];
        System.arraycopy(gz, 0, truncated, 0, truncated.length);

        var body = WebFetchService.maybeDecompress(truncated, "gzip");   // 不抛异常
        assertFalse(body.decompressed(), "坏包 → 保留原始字节继续");
        assertEquals(truncated.length, body.data().length);
    }

    @Test
    void gzipBytesAreNotRescuedByHeuristic() throws Exception {
        // 模拟"解压失败后仍拿着 gzip 字节走判定"——启发式必须跳过（mem.gov.cn 误导日志的成因）
        byte[] gz = gzip(gbkPage(null));
        var d = WebFetchService.decodeText(gz, "text/html");

        assertTrue(d.binarySkipped(), "gzip 魔数 → 跳过 GB18030 启发式");
        assertNotEquals("heuristic-redecode", d.source(), "不得把压缩垃圾'救'成正文");
    }

    @Test
    void highControlByteBodySkipsHeuristic() {
        byte[] raw = new byte[2000];
        for (int i = 0; i < raw.length; i += 2) {
            raw[i] = 0x00;              // 控制字节
            raw[i + 1] = (byte) 0xFF;   // 非法 UTF-8 → U+FFFD（足够多，本来会触发启发式）
        }
        var d = WebFetchService.decodeText(raw, "text/html");

        assertTrue(d.binarySkipped(), "控制字节占比 >2% → 判为二进制");
        assertEquals("fallback-utf8", d.source());
    }

    @Test
    void plainTextIsNotMistakenForBinary() throws Exception {
        byte[] gbk = gbkPage("<meta charset=\"gb2312\">");
        var body = WebFetchService.maybeDecompress(gbk, "");   // 非压缩体不应被动
        assertFalse(body.decompressed());

        var d = WebFetchService.decodeText(body.data(), "text/html");
        assertFalse(d.binarySkipped(), "正常文本不触发二进制护栏");
        assertTrue(d.text().contains(TITLE));
    }

    @Test
    void badHeaderCharsetFallsThroughToMeta() {
        byte[] raw = gbkPage("<meta charset=\"gb2312\">");
        var d = WebFetchService.decodeText(raw, "text/html; charset=not-a-charset");
        assertEquals("meta", d.source(), "非法 charset 名 → 继续往下判定");
        assertTrue(d.text().contains(TITLE));
    }
}
