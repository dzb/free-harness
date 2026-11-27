package com.jujin.harness.infra.web;

import com.jujin.harness.market.http.HttpClientFacade;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * **direct 通道**的 live 契约（真实网络，无 mock）——2026-11-22 用户实机：新浪财经页面
 * 经 direct 通道抓回来是乱码（{@code ���o5�(688825)}）。
 *
 * <p>为什么需要这条 live 用例：单元测试用的是**构造出来的 GBK 字节**，能证明解码逻辑正确，
 * 但证明不了"真实站点的字节形态会被判成 GBK"。而实机验证当时走的是 deepseek-fetch 通道
 * （服务端抓取成功就不回落 direct），等于 direct 通道一直没被真实数据验证过。
 *
 * <p>强制 direct 的做法：{@code deepseekApiKey = null} → {@link WebFetchService#fetch}
 * 跳过服务端抓取分支，直接走本地直连。
 *
 * <p>腾讯/新浪这类站点对 burst 敏感，本类只打 1 个请求；上游不可用时用 assumption 跳过。
 */
@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class WebFetchDirectLiveTest {

    /** 新浪财经个股页：响应头不带 charset，页面实为 GBK——正是用户报的那个 URL。 */
    private static final String SINA_URL =
        "https://finance.sina.com.cn/realstock/company/sh688825/nc.shtml";

    private static WebFetchService directOnly() {
        return new WebFetchService(new HttpClientFacade(10, 1, 300), null, null);
    }

    @Test
    void sinaGbkPageDecodesThroughDirectChannel() throws Exception {
        var svc = directOnly();
        var r = svc.fetch(SINA_URL, 20_000);

        assertEquals("direct", r.via(), "必须是本地直连通道（deepseek key 传 null）");

        // 标题是 GBK 解码的照妖镜：UTF-8 误读会产生 U+FFFD
        assertNotNull(r.title(), "标题不得为空");
        assertTrue(r.title().contains("长鑫科技"), "标题应为中文股票名，实际: " + r.title());
        assertFalse(r.title().contains("�"), "标题不得含替换字符: " + r.title());

        // 正文同样：既不能有替换字符，也要能读到中文关键词
        String content = r.content();
        assertTrue(content.length() > 500, "正文过短，疑似解码失败: " + content.length());
        assertTrue(content.contains("停牌") || content.contains("涨停") || content.contains("成交量"),
            "正文应含中文行情词，实际前 200 字: "
                + content.substring(0, Math.min(200, content.length())));
        long replaced = content.codePoints().filter(cp -> cp == 0xFFFD).count();
        assertEquals(0, replaced, "正文不得含替换字符（数量 " + replaced + "）");
    }
}
