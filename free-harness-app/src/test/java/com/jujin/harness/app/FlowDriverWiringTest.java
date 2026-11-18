package com.jujin.harness.app;

import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.ModuleEx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FlowDriver@default 贡献约束（审计 2026-11-19 S3-2 复盘钉子）。
 *
 * <p>背景：driver 曾驻 DataModule（领域错位），移 AppModule 时一度被误诊为
 * "与 freeway 内置 seed 冲突"——真相是**实验时忘删旧贡献点**，两个应用内模块
 * 都贡献 id "default" 才会启动失败。freeway 引擎对 contributed "default" 只
 * warn + putAll 覆盖（无内置容器贡献）。
 *
 * <p>本测试钉死两条事实：
 * <ol>
 *   <li>app 层（AppModule）贡献 → 全容器恰好一个 driver、MDC 执行器就位；</li>
 *   <li>第二个模块贡献同 id → 启动即 Duplicate（宁可失败不静默覆盖）。</li>
 * </ol>
 */
class FlowDriverWiringTest {

    static final class SecondDriverModule implements ModuleEx {
        @Override public void bind(Binder b) {
            b.contribute(FlowDriver.class).addDeferred("default",
                c -> new com.jujin.freeway.flow.FlowDriverDefault(c, null));
        }
    }

    @Test
    void appLayerContributionYieldsExactlyOneDriver() {
        // AgentApp 同款（autoDiscovery off 由 FreewayApp 控制这里等价——
        // Freeway.create(ModuleEx...) 不做额外发现）
        try (var c = Freeway.create(new AppModule())) {
            var drivers = c.extension(FlowDriver.class).all();
            assertEquals(1, drivers.size(),
                "AppModule 单贡献者 → 恰好一个 FlowDriver（实际 " + drivers.size() + "）");
        }
    }

    @Test
    void duplicateContributorFailsFast(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url", "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        try {
            // AppModule（生产贡献者）+ 另一个模块再贡献 "default" → 启动失败
            var e = assertThrows(IllegalStateException.class,
                () -> Freeway.create(new AppModule(), new SecondDriverModule()));
            assertTrue(e.getMessage().contains("Duplicate contribution id default"),
                "必须显式失败而不是静默覆盖: " + e.getMessage());
        } finally {
            System.clearProperty("harness.data.dir");
            System.clearProperty("harness.app.dir");
            System.clearProperty("freeway.db.url");
            System.clearProperty("freeway.db.username");
            System.clearProperty("freeway.db.password");
        }
    }
}
