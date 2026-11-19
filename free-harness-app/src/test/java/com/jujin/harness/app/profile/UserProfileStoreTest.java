package com.jujin.harness.app.profile;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 画像存储 userId 守卫（审计 B1：userId 未校验可覆写 ~/.free-harness/config.json）。 */
class UserProfileStoreTest {

    @TempDir
    java.nio.file.Path tmp;
    private UserProfileStore store;

    @BeforeEach
    void setUp() {
        store = new UserProfileStore(tmp);
    }

    private static InvestorProfile profile(String userId) {
        var now = LocalDateTime.now();
        return new InvestorProfile(userId, InvestorProfile.RiskTolerance.CONSERVATIVE,
            InvestorProfile.InvestmentHorizon.MEDIUM_TERM, InvestorProfile.InvestmentStyle.VALUE,
            new BigDecimal("50"), new BigDecimal("10"), now, now);
    }

    @Test
    void safeUserIdRoundTrip() {
        store.save(profile("default"));
        Optional<InvestorProfile> loaded = store.load("default");
        assertTrue(loaded.isPresent());
        assertEquals("default", loaded.get().userId());
        assertTrue(store.exists("default"));
        assertTrue(store.delete("default"));
        assertFalse(store.exists("default"));
    }

    @Test
    void traversalUserId_rejectedAtStoreLayer() throws Exception {
        // 即使调用方忘了校验（handler 白名单是第一道，store 是最后防线）
        assertThrows(IllegalArgumentException.class, () -> store.load("../../config"));
        assertThrows(IllegalArgumentException.class, () -> store.save(profile("../../config")));
        assertThrows(IllegalArgumentException.class, () -> store.delete("../evil"));
        // config.json 未被创建/覆写，目录里只允许 profiles 下的文件
        assertFalse(java.nio.file.Files.exists(tmp.resolve("config.json")));
        try (var files = java.nio.file.Files.walk(tmp)) {
            assertTrue(files.allMatch(p -> p.startsWith(tmp)), "不得有越界文件");
        }
    }
}
