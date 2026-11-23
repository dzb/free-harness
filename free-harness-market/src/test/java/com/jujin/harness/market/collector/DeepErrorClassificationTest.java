package com.jujin.harness.market.collector;

import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 网络错误 ≠ 「源端无此段」（2026-11-21 现场：`header parser received no bytes` 被记成
 * 源端无此段，水位线推进 → 数据被永久跳过）。
 */
class DeepErrorClassificationTest {

    private static final LocalDate SINCE = LocalDate.of(2019, 1, 1);
    private static final BackfillWindow.Window W =
        new BackfillWindow.Window(LocalDate.of(2019, 1, 1), LocalDate.of(2019, 3, 5));

    @BeforeEach
    void reset() {
        SourceHealth.resetForTests();
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
    }

    private static DataBackfillService svc(Path dir) {
        var s = new DataBackfillService(dir, null, null, null, null, null, null, null,
            null, null, null, null, null, null, null, null, null);
        s.sinceDate = SINCE;
        s.setRateHooksForTests(() -> 0L, ms -> { }, () -> false);
        return s;
    }

    @Test
    void transportErrorPropagatesAndNeverLooksLikeNoData(@TempDir Path dir) {
        var s = svc(dir);
        s.setWindowAttemptForTests((code, w) -> {
            throw new IOException("HTTP/1.1 header parser received no bytes");
        });

        var e = assertThrows(Exception.class, () -> s.deepenOne("600519", W));
        assertFalse(e instanceof DataBackfillService.RateLimitedException,
            "网络错误不是限流");
        assertTrue(String.valueOf(e.getMessage()).contains("header parser"), e.getMessage());
        assertEquals(0, s.rateLimitWaits(), "不得进退避");
    }

    @Test
    void successWithZeroBarsIsTheOnlyNoDataSignal(@TempDir Path dir) {
        var s = svc(dir);
        s.setWindowAttemptForTests((code, w) -> 0);
        assertEquals(0, assertDoesNotThrow(() -> s.deepenOne("600519", W)),
            "请求成功且 0 根 = 源端无此段（由调用方 markSegmentMissing）");
    }

    @Test
    void eastmoneyPayloadClassification() {
        String okEmpty = "{\"rc\":0,\"data\":{\"code\":\"600519\",\"klines\":[]}}";
        assertFalse(com.jujin.harness.market.client.EastmoneyKLineClient
            .isFailurePayload(okEmpty), "200 + rc=0 + klines 空 = 成功（真无数据）");

        assertTrue(com.jujin.harness.market.client.EastmoneyKLineClient
            .isFailurePayload("{\"rc\":102,\"data\":null}"), "rc≠0 = 失败");
        assertTrue(com.jujin.harness.market.client.EastmoneyKLineClient
            .isFailurePayload("{\"rc\":0}"), "缺 data = 失败");
        assertTrue(com.jujin.harness.market.client.EastmoneyKLineClient
            .isFailurePayload("<html>waf</html>"), "非 JSON = 失败");
    }

    @Test
    void rateLimitedStillWaitsWhenBlocked(@TempDir Path dir) {
        var s = svc(dir);
        var sleeps = new ArrayList<Long>();
        s.setRateHooksForTests(() -> 5_000L, sleeps::add, () -> false);
        s.setWindowAttemptForTests((code, w) -> {
            throw new DataBackfillService.RateLimitedException("blocked");
        });
        // 3 次退避后转 paused（不是当无数据）。等待按 1s 分段，so 断言退避次数而非睡眠切片数
        assertThrows(DataBackfillService.RateLimitPauseException.class,
            () -> s.deepenOne("600519", W));
        assertEquals(4, s.rateLimitWaits(), "3 次退避 + 第 4 次检测到仍限流 → 暂停");
    }
}
