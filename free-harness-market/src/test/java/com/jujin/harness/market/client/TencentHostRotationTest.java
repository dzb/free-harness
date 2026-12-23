package com.jujin.harness.market.client;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 腾讯 K 线三入口轮换 + 每入口独立冷却（参考 a-stock-data §1.2 实测）。
 *
 * <p>背景：单入口约 600 次后返回空/被 WAF 拦（2026-11-21 本机实测
 * {@code web.ifzq.gtimg.cn} 返回 HTTP 501 风控页，另两个入口正常），
 * 但这是**入口限流不是 IP 封禁**——必须冷却该入口 120s 后换下一个，
 * 不能升全局熔断把可用入口一起判死。
 */
class TencentHostRotationTest {

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final Map<String, Integer> calls = new ConcurrentHashMap<>();
    private TencentKLineClient client;

    @BeforeEach
    void setUp() {
        TencentRateLimiter.INSTANCE.resetForTests();
        TencentRateLimiter.INSTANCE.configure(50, 0);   // 测试不陪 500ms 配速
        TencentKLineClient.resetHostsForTests();
        TencentKLineClient.setClockForTests(now::get);
        client = new TencentKLineClient();
    }

    @AfterEach
    void tearDown() {
        TencentKLineClient.resetHostsForTests();
        TencentRateLimiter.INSTANCE.resetForTests();
        TencentRateLimiter.INSTANCE.configure(500, 100);
    }

    // ── helpers ─────────────────────────────────────────────

    private static String hostOf(String url) {
        return TencentKLineClient.HOSTS.stream().filter(url::startsWith).findFirst().orElse("?");
    }

    private void count(String url) {
        calls.merge(hostOf(url), 1, Integer::sum);
    }

    private int callsTo(int idx) {
        return calls.getOrDefault(TencentKLineClient.HOSTS.get(idx), 0);
    }

    private static String body(String key, String date, String close) {
        return "{\"code\":0,\"msg\":\"\",\"data\":{\"sh600519\":{\"" + key + "\":[[\""
            + date + "\",\"1562.00\",\"" + close + "\",\"1575.99\",\"1555.00\",\"27092.00\"]]}}}";
    }

    private static String bothKeys(String qfqBody, String dayBody) {
        return "{\"code\":0,\"data\":{\"sh600519\":{\"qfqday\":" + qfqBody
            + ",\"day\":" + dayBody + "}}}";
    }

    private static LocalDate from() { return LocalDate.of(2024, 11, 1); }
    private static LocalDate to() { return LocalDate.of(2024, 11, 30); }

    // ── 轮换 ────────────────────────────────────────────────

    @Test
    void firstHostFailsThenSecondServes() {
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                throw new IOException("WAF 501");
            }
            return new TencentKLineClient.HostResponse(200, body("qfqday", "2024-11-18", "1559.00"));
        });

        var bars = client.fetchQfq("600519", from(), to());

        assertEquals(1, bars.size(), "第二个入口应命中");
        assertEquals(1, callsTo(0), "入口 1 只打一次");
        assertEquals(1, callsTo(1), "入口 2 命中");
        assertEquals(0, callsTo(2), "命中后不再试入口 3");
        assertTrue(TencentKLineClient.hostsDownSnapshot().containsKey(TencentKLineClient.HOSTS.get(0)),
            "失败入口必须进入冷却");
    }

    @Test
    void historicalToDropsBarsOutsideRequestedWindow() {
        client.setHostCallForTests(url -> new TencentKLineClient.HostResponse(200,
            body("qfqday", "2024-12-18", "1559.00")));

        assertTrue(client.fetchQfq("600519", from(), to()).isEmpty(),
            "首屏不带日期也要在返回前按 to 过滤，不能把请求窗口后的数据交给调用方");
    }

    @Test
    void klineUsesTencentNewfqklineEndpoint() {
        String[] seen = new String[1];
        client.setHostCallForTests(url -> {
            seen[0] = url;
            return new TencentKLineClient.HostResponse(200,
                body("qfqday", "2024-11-18", "1559.00"));
        });

        assertEquals(1, client.fetchQfq("600519", from(), to()).size());
        assertNotNull(seen[0]);
        assertTrue(seen[0].contains("/appstock/app/newfqkline/get"), seen[0]);
    }

    @Test
    void http501IsHostLevelNotGlobalCircuitBreak() {
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
            }
            return new TencentKLineClient.HostResponse(200, body("day", "2024-11-18", "1559.00"));
        });

        assertEquals(1, client.fetchDay("600519", from(), to()).size());
        assertFalse(TencentRateLimiter.INSTANCE.isBlocked(),
            "入口 501 不得升级为全局熔断（否则另两个入口一起判死）");
    }

    @Test
    void perHostCooldownSkipsWithoutHammering() {
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                throw new IOException("boom");
            }
            return new TencentKLineClient.HostResponse(200, body("qfqday", "2024-11-18", "1559.00"));
        });

        client.fetchDay("600519", from(), to());
        client.fetchDay("600519", from(), to());
        client.fetchDay("600519", from(), to());

        assertEquals(1, callsTo(0), "冷却期内不得重复打已失败入口");
        assertEquals(3, callsTo(1), "后续请求直接走可用入口");
    }

    @Test
    void cooldownExpiresAfter120sAndHostRetried() {
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                throw new IOException("boom");
            }
            return new TencentKLineClient.HostResponse(200, body("qfqday", "2024-11-18", "1559.00"));
        });

        client.fetchDay("600519", from(), to());
        assertEquals(1, callsTo(0));
        now.addAndGet(TencentKLineClient.DEFAULT_HOST_COOLDOWN_MS + 1);
        client.fetchDay("600519", from(), to());
        assertEquals(2, callsTo(0), "冷却到期后重新试探该入口");
    }

    @Test
    void allHostsDownThrowsAndStopsCalling() {
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
        });

        var e = assertThrows(IllegalStateException.class,
            () -> client.fetchDay("600519", from(), to()));
        assertTrue(e.getMessage().contains("三入口"), e.getMessage());
        assertEquals(1, callsTo(0));
        assertEquals(1, callsTo(1));
        assertEquals(1, callsTo(2));

        // 三者都在冷却：下一次直接抛错，一个请求都不发
        assertThrows(IllegalStateException.class, () -> client.fetchDay("600519", from(), to()));
        assertEquals(3, callsTo(0) + callsTo(1) + callsTo(2), "冷却期不得再打（仍只 3 次）");
    }

    @Test
    void emptyDataObjectIsTreatedAsThrottledHost() {
        // 参考项目实测：入口限流时返回 {} / data={}（不是合法空数据）
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                return new TencentKLineClient.HostResponse(200, "{\"code\":0,\"data\":{}}");
            }
            return new TencentKLineClient.HostResponse(200, body("day", "2024-11-18", "1559.00"));
        });

        assertEquals(1, client.fetchDay("600519", from(), to()).size());
        assertEquals(1, callsTo(0));
        assertEquals(1, callsTo(1));
    }

    @Test
    void emptyBodyRotatesToNextHost() {
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                return new TencentKLineClient.HostResponse(200, "");
            }
            return new TencentKLineClient.HostResponse(200, body("day", "2024-11-18", "1559.00"));
        });

        assertEquals(1, client.fetchDay("600519", from(), to()).size(), "第一入口空响应 → 换下一个");
        assertEquals(1, callsTo(0));
        assertEquals(1, callsTo(1));
        assertTrue(TencentKLineClient.hostsDownSnapshot().containsKey(TencentKLineClient.HOSTS.get(0)));
    }

    // ── 真无数据 vs 限流 ────────────────────────────────────

    @Test
    void authoritativeEmptyIsNotTreatedAsThrottle() {
        // 未上市区间：入口正常返回 day=[]（还带 qt 字段）→ 这是"源端无此段"，不该换入口
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(200,
                "{\"code\":0,\"data\":{\"sh600519\":{\"day\":[]}}}");
        });

        assertTrue(client.fetchQfq("600519", from(), to()).isEmpty());
        assertEquals(1, callsTo(0), "合法空数据只打第一个入口");
        assertEquals(0, callsTo(1) + callsTo(2));
        assertTrue(TencentKLineClient.hostsDownSnapshot().isEmpty(), "合法空数据不冷却入口");
    }

    @Test
    void qfqFallsBackToDayKeyForNeverAdjustedStocks() {
        // 实测 688981：从未除权只有 day 键（此时复权价=原始价）
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(200,
                "{\"code\":0,\"data\":{\"sh600519\":{\"day\":[[\"2024-11-18\",\"110.61\",\"107.75\","
                    + "\"111.38\",\"107.30\",\"25541770.00\"]]}}}");
        });

        var bars = client.fetchQfq("600519", from(), to());
        assertEquals(1, bars.size(), "只有 day 键时 qfq 必须回落到 day");
        assertEquals(0, new java.math.BigDecimal("107.75").compareTo(bars.get(0).close()));
    }

    @Test
    void emptyQfqKeyDoesNotBorrowRawDayPrices() {
        // qfqday 存在但为空、day 有数据：不能拿原始价冒充复权价（会破坏锚点链）
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(200,
                bothKeys("[]", "[[\"2024-11-18\",\"1562.00\",\"1559.00\",\"1575.99\",\"1555.00\",\"27092.00\"]]"));
        });

        assertTrue(client.fetchQfq("600519", from(), to()).isEmpty());
        assertEquals(1, client.fetchDay("600519", from(), to()).size(), "raw 模式仍正常");
    }

    // ── 全局熔断仍然优先 ─────────────────────────────────────

    @Test
    void globalRateLimitBlockSkipsAllHostsWithoutCall() {
        TencentRateLimiter.INSTANCE.noteBlock();
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(200, body("qfqday", "2024-11-18", "1559.00"));
        });

        assertTrue(client.fetchDay("600519", from(), to()).isEmpty());
        assertEquals(0, callsTo(0) + callsTo(1) + callsTo(2), "全局熔断期间一个请求都不发");
    }

    // ── 三入口同时冷却（2026-11-21 事故回归）──────────────────────

    /** 让三个入口都返回 501 → 全部进入冷却。 */
    private void coolDownAllHosts() {
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
        });
        assertThrows(IllegalStateException.class, () -> client.fetchDay("600519", from(), to()));
    }

    @Test
    void allHostsCoolingDownTrueOnlyWhenEveryHostIsCooling() {
        assertFalse(TencentKLineClient.allHostsCoolingDown(), "未请求过：没有入口在冷却");

        // 只有一个入口失败 → 另外两个仍可用
        client.setHostCallForTests(url -> {
            count(url);
            if (url.startsWith(TencentKLineClient.HOSTS.get(0))) {
                return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
            }
            return new TencentKLineClient.HostResponse(200, body("day", "2024-11-18", "1559.00"));
        });
        assertEquals(1, client.fetchDay("600519", from(), to()).size());
        assertEquals(1, TencentKLineClient.hostsDownSnapshot().size());
        assertFalse(TencentKLineClient.allHostsCoolingDown(), "部分冷却 ≠ 全冷却");

        // 再让剩下两个也 501 → 三入口全冷却
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
        });
        assertThrows(IllegalStateException.class, () -> client.fetchDay("600519", from(), to()));
        assertTrue(TencentKLineClient.allHostsCoolingDown(), "三入口都在冷却");

        // 冷却到期（clock 前进 > 120s）→ 不再全冷却
        now.addAndGet(TencentKLineClient.DEFAULT_HOST_COOLDOWN_MS + 1);
        assertFalse(TencentKLineClient.allHostsCoolingDown(), "冷却到期后不再是全冷却");
    }

    @Test
    void allHostsCoolingThrowsDedicatedTypeWithoutAnyRequest() {
        // 耗尽路径：三入口都 501 → 抛专门类型（不是普通 IllegalStateException 语义）
        client.setHostCallForTests(url -> {
            count(url);
            return new TencentKLineClient.HostResponse(501, "<html>waf</html>");
        });
        var exhausted = assertThrows(TencentHostsCoolingDownException.class,
            () -> client.fetchDay("600519", from(), to()));
        assertTrue(exhausted.rateLimited(), "三入口不可用按限流处理");
        assertTrue(exhausted.getMessage().contains("三入口均不可用"), exhausted.getMessage());
        assertEquals(3, callsTo(0) + callsTo(1) + callsTo(2), "三个入口各试一次");

        // 入口路径：进入时三入口全冷却 → 直接抛同一类型，一个请求都不发
        var entry = assertThrows(TencentHostsCoolingDownException.class,
            () -> client.fetchDay("600519", from(), to()));
        assertTrue(entry.rateLimited());
        assertEquals(3, callsTo(0) + callsTo(1) + callsTo(2), "全冷却期不得再打任何入口");
    }

    @Test
    void unavailableNowTrueOnGlobalBlockOrAllHostsCooling() {
        assertFalse(TencentKLineClient.unavailableNow(), "正常状态：可以打腾讯");

        // 全局熔断
        TencentRateLimiter.INSTANCE.noteBlock();
        assertTrue(TencentKLineClient.unavailableNow(), "全局熔断 → 此刻不打腾讯");
        assertFalse(TencentKLineClient.allHostsCoolingDown(), "全局熔断不是入口冷却");
        TencentRateLimiter.INSTANCE.resetForTests();
        assertFalse(TencentKLineClient.unavailableNow());

        // 入口级：三入口同时冷却（全局未熔断）
        coolDownAllHosts();
        assertFalse(TencentRateLimiter.INSTANCE.isBlocked(), "入口 501 不升级全局熔断");
        assertTrue(TencentKLineClient.unavailableNow(), "三入口全冷却 → 同样按限流处理");

        // 冷却到期 → 恢复可打
        now.addAndGet(TencentKLineClient.DEFAULT_HOST_COOLDOWN_MS + 1);
        assertFalse(TencentKLineClient.unavailableNow());
    }

    @Test
    void twoHostsListedAsDocumented() {
        assertEquals(List.of("https://web.ifzq.gtimg.cn",
            "https://proxy.finance.qq.com/ifzqgtimg",
            "https://ifzq.gtimg.cn"), TencentKLineClient.HOSTS);
    }
}
