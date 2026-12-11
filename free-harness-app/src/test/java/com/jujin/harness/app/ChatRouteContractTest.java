package com.jujin.harness.app;

import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.harness.app.backtest.BacktestModule;
import com.jujin.harness.app.diagnosis.DiagnosisModule;
import com.jujin.harness.app.ops.OpsModule;
import com.jujin.harness.app.portfolio.PortfolioModule;
import com.jujin.harness.app.scheduler.SchedulerModule;
import com.jujin.harness.market.DataModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * chat 路由清单契约（B4 拆分前后不变）：path+method 集合与顺序不变。
 * 运行时真源仍是 /api/routes；这里钉住拆分不会丢路由或改方法。
 */
class ChatRouteContractTest {

    private static final List<String> EXPECTED_CHAT_ROUTES = List.of(
        "POST /api/chat",
        "GET /api/chat/history",
        "GET /api/chat/search",
        "GET /api/chat/stream",
        "POST /api/chat/stream",
        "DELETE /api/chat/session",
        "POST /api/chat/session/new",
        "POST /api/chat/session/switch",
        "POST /api/chat/session/truncate",
        "POST /api/chat/session/regenerate",
        "POST /api/chat/session/rename",
        "POST /api/chat/hitl/respond",
        "GET /api/chat/status",
        "POST /api/chat/stop",
        "POST /api/chat/steer",
        "POST /api/chat/queue",
        "GET /api/chat/queue",
        "DELETE /api/chat/queue",
        "GET /api/chat/hitl/pending",
        "GET /api/chat/approval/mode",
        "POST /api/chat/approval/mode",
        "POST /api/chat/attachment",
        "POST /api/chat/diagnosis");

    @AfterEach
    void clearSandbox() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        System.clearProperty("freeway.db.password");
        System.clearProperty("harness.data.dir");
        System.clearProperty("harness.app.dir");
        System.clearProperty("freeway.data.warmup.skip");
        System.clearProperty("freeway.data.catchup.skip");
        System.clearProperty("freeway.scheduler.daily.skip");
    }

    @Test
    void chatRoutesAreAllRegisteredInOrder(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url",
            "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        var appDbs = (com.jujin.harness.market.store.db.AppDatabases) null;
        var accounts = (com.jujin.harness.market.store.AccountStore) null;
        try (var c = Freeway.create(
                new AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new DiagnosisModule(), new BacktestModule(),
                new PortfolioModule(), new OpsModule(),
                new SchedulerModule(), new FlowModule(), new HttpModule())) {
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(com.jujin.harness.market.store.AccountStore.class);

            List<String> chatRoutes = c.extension(Route.class).all().stream()
                .map(r -> r.method() + " " + r.path())
                .filter(s -> s.endsWith("/api/chat") || s.contains("/api/chat/"))
                .toList();

            assertEquals(EXPECTED_CHAT_ROUTES, chatRoutes, "chat 路由清单/顺序必须保持不变");

            List<String> programRoutes = c.extension(Route.class).all().stream()
                .map(r -> r.method() + " " + r.path())
                .filter(s -> s.endsWith("/api/program") || s.contains("/api/program/"))
                .toList();
            assertEquals(List.of(
                    "GET /api/program/notices",
                    "POST /api/program/notices/read",
                    "DELETE /api/program/notices"),
                programRoutes, "程序通知路由必须注册且顺序稳定");

            // 旧外壳不得残留（拆分后无兼容类）
            assertThrows(ClassNotFoundException.class,
                () -> Class.forName("com.jujin.harness.app.chat.handler.ChatHandlers"),
                "旧 ChatHandlers 兼容壳必须删除");
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
        }
    }
}
