package com.jujin.harness.app;

import com.jujin.freeway.flow.FlowDriver;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.ModuleEx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FlowDriver@default 贡献约束与执行器生命周期（审计 2026-11-19 S3-2 复盘钉子）。
 *
 * <p>背景：driver 曾驻 DataModule（领域错位），移 AppModule 时一度被误诊为
 * "与 freeway 内置 seed 冲突"——真相是**实验时忘删旧贡献点**，两个应用内模块
 * 都贡献 id "default" 才会启动失败。freeway 引擎对 contributed "default" 只
 * warn + putAll 覆盖（无内置容器贡献）。
 *
 * <p>本测试钉死三条事实：
 * <ol>
 *   <li>app 层（AppModule）贡献 → 全容器恰好一个 driver；</li>
 *   <li>第二个模块贡献同 id → 启动即 Duplicate（宁可失败不静默覆盖）；</li>
 *   <li>执行器生命周期（复核收口）：FlowExecutor 是容器拥有的 singleton——
 *       容器 stop 后 isShutdown=true；两个容器各自独立（互不泄漏）。</li>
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
        System.setProperty("harness.home", dir.resolve("data").toString());
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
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
            System.clearProperty("harness.home");
            System.clearProperty("harness.data.dir");
            System.clearProperty("freeway.db.url");
            System.clearProperty("freeway.db.username");
            System.clearProperty("freeway.db.password");
        }
    }

    /** 复核收口：容器 stop → FlowExecutor 关闭（生命周期由容器拥有，非静态引用）。 */
    @Test
    void flowExecutorShutsDownWithContainer(@TempDir Path dir) {
        System.setProperty("harness.home", dir.resolve("data").toString());
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url", "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        try {
            Container c = Freeway.create(new AppModule());
            try {
                // 触发 driver realization（deferred 工厂解析 FlowExecutor）
                assertEquals(1, c.extension(FlowDriver.class).all().size());
                FlowExecutor ex = c.get(FlowExecutor.class);
                assertFalse(ex.isShutdown(), "运行中容器执行器必须存活");
                c.close();
                assertTrue(ex.isShutdown(), "容器 stop 必须关闭 FlowExecutor（RuntimeHook.stop）");
            } finally {
                c.close();   // 幂等兜底（断言失败路径也不留活容器）
            }
        } finally {
            System.clearProperty("harness.home");
            System.clearProperty("harness.data.dir");
            System.clearProperty("freeway.db.url");
            System.clearProperty("freeway.db.username");
            System.clearProperty("freeway.db.password");
        }
    }

    /** 复核收口：两个容器各自持有独立 FlowExecutor——close 其一不影响另一个。 */
    @Test
    void twoContainersOwnDistinctExecutors() {
        Container c1 = Freeway.create(new AppModule());
        Container c2 = Freeway.create(new AppModule());
        try {
            FlowExecutor e1 = c1.get(FlowExecutor.class);
            FlowExecutor e2 = c2.get(FlowExecutor.class);
            assertNotSame(e1, e2, "静态引用会让两个容器共享同一 slot——必须各自实例");
            c1.close();
            assertTrue(e1.isShutdown(), "c1 stop → e1 关闭");
            assertFalse(e2.isShutdown(), "c1 stop 不得波及 c2 的执行器");
        } finally {
            c1.close();
            c2.close();
        }
    }

    /** 收尾项：后台共享 executor 由容器拥有，stop 必须关闭且不泄漏。 */
    @Test
    void backgroundExecutorShutsDownWithContainer(@TempDir Path dir) {
        System.setProperty("harness.home", dir.resolve("data").toString());
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url", "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        try {
            Container c = Freeway.create(new AppModule());
            try {
                BackgroundExecutor ex = c.get(BackgroundExecutor.class);
                assertFalse(ex.isShutdown(), "running container background executor must be alive");
                c.close();
                assertTrue(ex.isShutdown(), "container stop must close BackgroundExecutor");
            } finally {
                c.close();
            }
        } finally {
            System.clearProperty("harness.home");
            System.clearProperty("harness.data.dir");
            System.clearProperty("freeway.db.url");
            System.clearProperty("freeway.db.username");
            System.clearProperty("freeway.db.password");
        }
    }
}
