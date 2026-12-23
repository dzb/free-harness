package com.jujin.harness.market.client;

import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.minute.MinuteBar;
import com.jujin.harness.market.minute.MinutePeriod;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 腾讯分钟线：字段顺序（time,open,**close**,high,low,volume）与入口轮换。
 *
 * <p>字段顺序与日线不同，错位会把「最高价」当收盘价——这是本测试的重点。
 */
class TencentMinuteClientTest {

    private static final String BODY = """
        {"code":0,"msg":"","data":{"sh600519":{"m5":[
          ["202611251455","1470.00","1475.66","1480.00","1468.96","8044.40",{},"6.4351"],
          ["202611251500","1474.03","1474.84","1477.99","1472.00","4796.10",{},"3.8366"]
        ],"prec":"1474.84"},"qt":{"sh600519":[]}}}
        """;

    private final AtomicInteger calls = new AtomicInteger();
    private final List<String> urls = new ArrayList<>();
    private TencentMinuteClient client;

    @BeforeEach
    void setUp() {
        TencentRateLimiter.INSTANCE.resetForTests();
        TencentRateLimiter.INSTANCE.configure(0, 0);
        TencentKLineClient.resetHostsForTests();
        CollectSettings.setTencentDisabled(false);
        client = new TencentMinuteClient();
    }

    @AfterEach
    void tearDown() {
        TencentRateLimiter.INSTANCE.resetForTests();
        TencentKLineClient.resetHostsForTests();
        CollectSettings.setTencentDisabled(false);
    }

    @Test
    void parsesTencentFieldOrder() throws Exception {
        client.setRawFetcherForTests(url -> {
            urls.add(url);
            return BODY;
        });
        List<MinuteBar> bars = client.fetch("600519", MinutePeriod.M5, 100);

        assertEquals(2, bars.size());
        MinuteBar b = bars.get(0);
        assertEquals(LocalDate.of(2026, 11, 25), b.date());
        assertEquals(14, b.time().getHour());
        assertEquals(55, b.time().getMinute());
        assertEquals(0, b.open().compareTo(new java.math.BigDecimal("1470.00")));
        assertEquals(0, b.close().compareTo(new java.math.BigDecimal("1475.66")));
        assertEquals(0, b.high().compareTo(new java.math.BigDecimal("1480.00")));
        assertEquals(0, b.low().compareTo(new java.math.BigDecimal("1468.96")));
        assertEquals(8044L, b.volume());
        assertEquals(0.064351, b.turnoverPct(), 1e-9);

        assertTrue(urls.get(0).contains("/appstock/app/kline/mkline?param=sh600519,m5,,100"),
            urls.get(0));
    }

    @Test
    void clampsCountToServerMaximum() throws Exception {
        client.setRawFetcherForTests(url -> {
            urls.add(url);
            return BODY;
        });
        client.fetch("600519", MinutePeriod.M5, 5000);
        assertTrue(urls.get(0).endsWith("m5,,640"), urls.get(0));
    }

    @Test
    void rotatesToNextHostWhenPayloadIsBad() throws Exception {
        client.setRawFetcherForTests(url -> {
            urls.add(url);
            return calls.getAndIncrement() == 0 ? "<html>waf</html>" : BODY;
        });
        List<MinuteBar> bars = client.fetch("600519", MinutePeriod.M5, 10);

        assertEquals(2, bars.size());
        assertEquals(2, calls.get());
        assertTrue(urls.get(0).startsWith(TencentMinuteClient.HOSTS.get(0)));
        assertTrue(urls.get(1).startsWith(TencentMinuteClient.HOSTS.get(1)));
        assertNotNull(TencentKLineClient.hostDownUntil(TencentMinuteClient.HOSTS.get(0)));
    }

    @Test
    void knownRedirectingHostIsLastForMinute() {
        assertEquals(List.of(
            "https://ifzq.gtimg.cn",
            "https://proxy.finance.qq.com/ifzqgtimg",
            "https://web.ifzq.gtimg.cn"), TencentMinuteClient.HOSTS);
    }

    @Test
    void allHostsBadIsIoExceptionNotEmptyList() {
        client.setRawFetcherForTests(url -> "<html>waf</html>");
        assertThrows(IOException.class, () -> client.fetch("600519", MinutePeriod.M5, 10));
    }

    @Test
    void beijingExchangeReturnsEmptyWithoutRequest() throws Exception {
        client.setRawFetcherForTests(url -> {
            calls.incrementAndGet();
            return BODY;
        });
        assertTrue(client.fetch("920001", MinutePeriod.M5, 10).isEmpty());
        assertEquals(0, calls.get());
    }

    @Test
    void tencentDisabledSwitchShortCircuits() throws Exception {
        CollectSettings.setTencentDisabled(true);
        client.setRawFetcherForTests(url -> {
            calls.incrementAndGet();
            return BODY;
        });
        assertTrue(client.fetch("600519", MinutePeriod.M5, 10).isEmpty());
        assertEquals(0, calls.get());
    }
}
