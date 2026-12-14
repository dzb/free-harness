package com.jujin.harness.factor.panel;

import com.jujin.harness.factor.dsl.FactorDslRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * E5a 自定义因子面板 key/读写契约（预期红）：key 全维度隔离；
 * write/read/has 同 key 可读写、不同 key/date 不串。
 */
class CustomFactorPanelStoreContractTest {

    @TempDir
    Path dir;

    private FactorDslRegistry registry() {
        var r = new FactorDslRegistry(dir.resolve("reg"));
        assertTrue(r.createDraft("cv", "cv", "", "factor cv { value: close; }",
            List.of(), "u").ok());
        return r;
    }

    private static Map<String, Object> params(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void keyDimensionsAreIsolated() {
        var registry = registry();
        var revision = new AtomicReference<>("r1");
        var store = new CustomFactorPanelStore(dir.resolve("panels"), registry, revision::get);

        var base = store.key("custom:cv@1", params("w", 3, "b", true), "CN");
        assertEquals(base, store.key("cv", params("b", true, "w", 3), null),
            "同 ref/params（键序无关）/universe 默认 CN/revision 应同 key");

        assertNotEquals(base, store.key("custom:cv@1", params("w", 4, "b", true), "CN"),
            "不同 params 必须不同 key");
        assertNotEquals(base, store.key("custom:cv@1", params("w", 3, "b", true), "US"),
            "不同 universe 必须不同 key");
        revision.set("r2");
        assertNotEquals(base, store.key("custom:cv@1", params("w", 3, "b", true), "CN"),
            "不同 dataRevision 必须不同 key");

        var artifact = registry.resolve("custom:cv@1");
        assertEquals(artifact.sourceHash(), base.sourceHash(), "sourceHash 必须入 key");
        assertEquals(artifact.dslVersion(), base.dslVersion(), "dslVersion 必须入 key");
        assertEquals(artifact.fieldRegistry(), base.fieldRegistry(), "fieldRegistry 必须入 key");
        assertEquals("custom:cv@1", base.factorRef());

        var changed = new CustomFactorPanelStore.PanelKey(base.factorRef(), base.version() + 1,
            base.sourceHash(), base.dslVersion(), base.fieldRegistry(), base.paramsHash(),
            base.universe(), base.dataRevision());
        assertNotEquals(base, changed, "factor 版本必须入 key");
        var sourceChanged = new CustomFactorPanelStore.PanelKey(base.factorRef(), base.version(),
            base.sourceHash() + "x", base.dslVersion(), base.fieldRegistry(),
            base.paramsHash(), base.universe(), base.dataRevision());
        assertNotEquals(base, sourceChanged, "sourceHash 变化必须改变 key");
        var dslChanged = new CustomFactorPanelStore.PanelKey(base.factorRef(), base.version(),
            base.sourceHash(), base.dslVersion() + 1, base.fieldRegistry(),
            base.paramsHash(), base.universe(), base.dataRevision());
        assertNotEquals(base, dslChanged, "dslVersion 变化必须改变 key");
        var fieldChanged = new CustomFactorPanelStore.PanelKey(base.factorRef(), base.version(),
            base.sourceHash(), base.dslVersion(), base.fieldRegistry() + 1,
            base.paramsHash(), base.universe(), base.dataRevision());
        assertNotEquals(base, fieldChanged, "fieldRegistry 变化必须改变 key");

        // 新版本因子（同 id）key 必须不同。
        assertTrue(registry.delete("cv", 1).ok());
        assertTrue(registry.createDraft("cv", "cv", "", "factor cv { value: volume; }",
            List.of(), "u").ok());
        var v2 = store.key("custom:cv@2", params("w", 3, "b", true), "CN");
        assertNotEquals(base.factorRef(), v2.factorRef());
        assertNotEquals(base, v2);
        assertNotEquals(base.sourceHash(), v2.sourceHash());
    }

    @Test
    void writeReadHasIsolateKeysAndDates() {
        var registry = registry();
        var revision = new AtomicReference<>("r1");
        var root = dir.resolve("panels");
        var store = new CustomFactorPanelStore(root, registry, revision::get);

        var k1 = store.key("cv", params("w", 3), "CN");
        var k2 = store.key("cv", params("w", 5), "CN");
        var k3 = store.key("cv", params("w", 3), "US");
        var d1 = "2026-12-01";
        var d2 = "2026-12-02";

        assertFalse(store.has(k1, d1), "未写前 has=false");
        store.write(k1, d1, Map.of("c1", 10.0, "c2", 20.0));
        store.write(k1, d2, Map.of("c1", 11.0));
        store.write(k2, d1, Map.of("c1", 99.0));
        store.write(k3, d2, Map.of("c9", 9.0));

        assertTrue(store.has(k1, d1));
        assertTrue(store.has(k1, d2));
        assertFalse(store.has(k1, "2026-12-03"));
        assertEquals(Map.of("c1", 10.0, "c2", 20.0), store.read(k1, d1));
        assertEquals(Map.of("c1", 11.0), store.read(k1, d2));
        assertEquals(Map.of("c1", 99.0), store.read(k2, d1),
            "不同 params key 不得串");
        assertEquals(Map.of("c9", 9.0), store.read(k3, d2),
            "不同 universe key 不得串");
        assertTrue(store.read(k2, d2).isEmpty());

        revision.set("r2");
        var k1r2 = store.key("cv", params("w", 3), "CN");
        assertNotEquals(k1, k1r2);
        assertFalse(store.has(k1r2, d1), "dataRevision 变化后不得命中旧面板");
    }
}
