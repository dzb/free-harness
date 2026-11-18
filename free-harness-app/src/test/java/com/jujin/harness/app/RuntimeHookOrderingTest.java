package com.jujin.harness.app;

import com.jujin.harness.app.diagnosis.DiagnosisModule;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.db.AppDatabases;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.harness.market.DataModule;
import com.jujin.harness.app.scheduler.SchedulerModule;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The runtime-hook ordering graph under Freeway 1.5.6, where boot validates
 * ordering references strictly: {@code before/after} naming an id no installed
 * module contributes fails startup ({@code Extension.validateOrdering}), and
 * {@code beforeIfPresent/afterIfPresent} is the form that tolerates an absent
 * companion. Both halves matter here — the app's hooks order against hooks other
 * modules own, so a typo and a layering violation look identical until boot.
 */
class RuntimeHookOrderingTest {

    @AfterEach
    void clearDbKeys() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        System.clearProperty("freeway.db.password");
        // DataLayout 沙箱：整容器启动会经 AccountStore/AppDatabases 触碰真库
        System.clearProperty("harness.data.dir");
        System.clearProperty("harness.app.dir");
    }

    @Test
    void fullModuleSetResolvesEveryOrderingReference(@TempDir Path dir) {
        // The composition AgentApp starts: every before/after target is contributed,
        // so strict validation passes. A renamed or removed hook id fails here.
        useTempDb(dir);
        try (var c = Freeway.create(
                new AppModule(), new DbModule(), new DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new DiagnosisModule(), new SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            assertDoesNotThrow(() -> c.extension(RuntimeHook.class).validateOrdering());
        }
    }

    @Test
    void eachLayerBootsWithoutItsCompanion(@TempDir Path dir) {
        // AppModule orders against DataModule's "data.warmup" and DataModule against
        // AppModule's "app.events". Those are cross-layer references, and neither layer
        // carries the other, so both must use the conditional form: a container holding
        // one layer alone is a legitimate composition and must still start.
        useTempDb(dir);
        assertDoesNotThrow(() -> {
            try (var c = Freeway.create(new AppModule())) {
                c.extension(RuntimeHook.class).validateOrdering();
            }
            try (var c = Freeway.create(new DbModule(), new DataModule())) {
                c.extension(RuntimeHook.class).validateOrdering();
            }
        });
    }

    private void useTempDb(Path dir) {
        System.setProperty("freeway.db.url", "jdbc:sqlite:" + dir.resolve("ordering.db"));
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        // DataLayout 沙箱（否则 AccountStore/AppDatabases/MemoryStore 会写进
        // 真实的 ~/.free-harness —— 2026-11-07 实测污染过 shared/experiments.db）
        Path dataDir = dir.resolve("harness-data");
        System.setProperty("harness.data.dir", dataDir.toString());
        System.setProperty("harness.app.dir", dataDir.resolve("app").toString());
    }
}