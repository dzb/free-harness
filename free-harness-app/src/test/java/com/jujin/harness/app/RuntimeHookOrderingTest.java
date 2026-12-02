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
        System.clearProperty("freeway.data.warmup.skip");
        System.clearProperty("freeway.data.catchup.skip");
        System.clearProperty("freeway.scheduler.daily.skip");
    }

    @Test
    void fullModuleSetResolvesEveryOrderingReference(@TempDir Path dir) {
        // The composition AgentApp starts: every before/after target is contributed,
        // so strict validation passes. A renamed or removed hook id fails here.
        useTempDb(dir);
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        AccountStore accounts = null;
        try (var c = Freeway.create(
                new AppModule(), new DbModule(), new DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new DiagnosisModule(), new SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(AccountStore.class);
            assertDoesNotThrow(() -> c.extension(RuntimeHook.class).validateOrdering());
        } finally {
            // Windows：容器 stop 钩子可能重开惰性库；测试侧再关一次，保证 @TempDir 可删
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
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
            com.jujin.harness.market.store.db.AppDatabases appDbs = null;
            AccountStore accounts = null;
            try (var c = Freeway.create(new DbModule(), new DataModule())) {
                appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
                accounts = c.get(AccountStore.class);
                c.extension(RuntimeHook.class).validateOrdering();
            } finally {
                if (appDbs != null) appDbs.close();
                if (accounts != null) accounts.closeAccountDbs();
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
        // 禁网 + 不启动采集：data-warmup 会领 DbActivityGuard 采集租约并做网络采集，
        // 在测试 JVM 里会拖住后续 BacktestRunService 用例（2026-11-26 实测 cancel 用例超时）
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.scheduler.daily.skip", "true");
    }
}