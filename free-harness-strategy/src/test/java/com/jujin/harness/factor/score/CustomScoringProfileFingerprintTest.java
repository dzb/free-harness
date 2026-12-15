package com.jujin.harness.factor.score;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** E5b-2 画像指纹契约：64 位小写 hex、键序无关、覆盖 id+weights、不含 name。 */
class CustomScoringProfileFingerprintTest {

    private static CustomScoringProfile profile(String id, String name, Map<String, Double> w) {
        return new CustomScoringProfile(id, name, w);
    }

    @Test
    void fingerprintIsStableLowerHexAndOrderIndependent() {
        var a = new LinkedHashMap<String, Double>();
        a.put("momentum", 0.5);
        a.put("value", 1.0);
        a.put("custom:fa@1", 2.0);
        var b = new LinkedHashMap<String, Double>();
        b.put("custom:fa@1", 2.0);
        b.put("value", 1.0);
        b.put("momentum", 0.5);

        String fpA = CustomScoringProfileStore.fingerprint(profile("p1", "名A", a));
        assertNotNull(fpA);
        assertTrue(fpA.matches("[0-9a-f]{64}"), "应为 64 位小写 hex: " + fpA);
        assertEquals(fpA, CustomScoringProfileStore.fingerprint(profile("p1", "名A", a)),
            "相同 id+weights 恒定");
        assertEquals(fpA, CustomScoringProfileStore.fingerprint(profile("p1", "名B", b)),
            "weights 迭代顺序与 name 不应改变指纹");
    }

    @Test
    void fingerprintCoversWeightsAndIdButNotName() {
        String base = CustomScoringProfileStore.fingerprint(
            profile("p1", "name", Map.of("momentum", 1.0)));
        assertEquals(base, CustomScoringProfileStore.fingerprint(
            profile("p1", "another-name", Map.of("momentum", 1.0))), "仅改 name 指纹不变");
        assertNotEquals(base, CustomScoringProfileStore.fingerprint(
            profile("p1", "name", Map.of("momentum", 2.0))), "改权重指纹必须变");
        assertNotEquals(base, CustomScoringProfileStore.fingerprint(
            profile("p2", "name", Map.of("momentum", 1.0))), "改 id 指纹必须变");
    }

    @Test
    void nullProfileRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> CustomScoringProfileStore.fingerprint(null));
    }
}
