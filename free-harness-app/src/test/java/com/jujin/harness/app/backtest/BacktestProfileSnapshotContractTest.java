package com.jujin.harness.app.backtest;

import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.score.CustomScoringProfileStore;
import com.jujin.harness.factor.score.DefaultCustomFactorScorer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5b-2 resolveProfile 快照语义：pin 后 PUT 修改/删除画像不影响已解析快照。 */
class BacktestProfileSnapshotContractTest {

    @TempDir
    Path dir;

    @Test
    void pinnedSnapshotSurvivesLaterProfileUpdateAndDelete() throws Exception {
        var registry = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(registry.createDraft("fa", "fa", "",
            "factor fa { value: close; }", List.of(), "u").ok());
        assertTrue(registry.markValidated("fa", 1, "v").ok());
        var profiles = new CustomScoringProfileStore(dir.resolve("profiles"));
        var original = new CustomScoringProfile("p1", "旧名",
            Map.of("custom:fa@1", 1.0));
        profiles.create(original);
        var panels = new CustomFactorPanelStore(dir.resolve("panels"), registry, () -> "r1");
        var service = new BacktestRunService(null, null, null, null, null, null, null, null,
            1, profiles, registry, new DefaultCustomFactorScorer(), panels);

        var pinned = service.resolveProfile(Map.of("profileId", "p1"));
        assertNotNull(pinned);
        String oldFingerprint = CustomScoringProfileStore.fingerprint(original);
        assertEquals(1.0, pinned.profile().weights().get("custom:fa@1"));
        assertEquals(1.0, pinned.pin().weights().get("custom:fa@1"));
        assertEquals(oldFingerprint, pinned.pin().fingerprint());

        // 模拟 PUT 修改权重后：已 resolve 的快照保持提交时旧值。
        var updated = new CustomScoringProfile("p1", "新名",
            Map.of("custom:fa@1", 2.0));
        assertNotNull(profiles.update(updated));
        String newFingerprint = CustomScoringProfileStore.fingerprint(updated);
        assertNotEquals(oldFingerprint, newFingerprint);
        assertEquals(2.0, profiles.get("p1").weights().get("custom:fa@1"));

        assertEquals(1.0, pinned.profile().weights().get("custom:fa@1"),
            "pinned profile 权重不得随 PUT 变化");
        assertEquals(1.0, pinned.pin().weights().get("custom:fa@1"),
            "pin 快照权重不得随 PUT 变化");
        assertEquals(oldFingerprint, pinned.pin().fingerprint(),
            "pin 指纹必须保持旧值");
        @SuppressWarnings("unchecked")
        var weights = (Map<String, Double>) pinned.pin().toJson().get("weights");
        assertEquals(1.0, weights.get("custom:fa@1"));

        // 新 resolve 才看到 PUT 后的新画像。
        var pinnedNew = service.resolveProfile(Map.of("profileId", "p1"));
        assertEquals(newFingerprint, pinnedNew.pin().fingerprint());
        assertEquals(2.0, pinnedNew.pin().weights().get("custom:fa@1"));

        // 删除画像后，已 pin 的旧快照仍可读；重新 resolve 才失败。
        assertTrue(profiles.delete("p1"));
        assertEquals(oldFingerprint, pinned.pin().fingerprint());
        assertEquals(1.0, pinned.pin().weights().get("custom:fa@1"));
        var gone = assertThrows(IllegalArgumentException.class,
            () -> service.resolveProfile(Map.of("profileId", "p1")));
        assertTrue(gone.getMessage().contains("画像不存在"), gone.getMessage());
    }
}
