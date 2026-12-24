package com.jujin.harness.app;

import com.jujin.harness.app.diagnosis.DiagnosisModule;

import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.app.backtest.BacktestModule;
import com.jujin.harness.app.ops.OpsModule;
import com.jujin.harness.app.portfolio.PortfolioModule;
import com.jujin.harness.app.scheduler.SchedulerModule;
import com.jujin.harness.market.DataModule;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 诊断测试：整容器 AbilityRegistry 的实际内容（跨模块 contribute 聚合验证）。 */
class AbilityRegistryDiagnosticTest {

    @AfterEach
    void clearSandbox() {
        System.clearProperty("freeway.db.url");
        System.clearProperty("freeway.db.username");
        System.clearProperty("freeway.db.password");
        System.clearProperty("harness.home");
        System.clearProperty("harness.data.dir");
        System.clearProperty("freeway.data.warmup.skip");
        System.clearProperty("freeway.data.catchup.skip");
        System.clearProperty("freeway.scheduler.daily.skip");
    }

    @Test
    void registryContainsAllCrossModuleAbilities(@TempDir Path dir) {
        System.setProperty("harness.home", dir.resolve("data").toString());
        System.setProperty("harness.data.dir", dir.resolve("app").toString());
        System.setProperty("freeway.db.url", "jdbc:sqlite:" + dir.resolve("m.db") + "?busy_timeout=10000");
        System.setProperty("freeway.db.username", "sa");
        System.setProperty("freeway.db.password", "");
        // 禁网 + 不启动采集：data-warmup 会领 DbActivityGuard 采集租约做网络采集，
        // 在测试 JVM 里会拖住后续 BacktestRunService 用例（2026-11-26 实测）
        System.setProperty("freeway.data.warmup.skip", "true");
        System.setProperty("freeway.data.catchup.skip", "true");
        System.setProperty("freeway.scheduler.daily.skip", "true");
        com.jujin.harness.market.store.db.AppDatabases appDbs = null;
        com.jujin.harness.market.store.AccountStore accounts = null;
        try (var c = Freeway.create(
                new AppModule(),
                new com.jujin.harness.app.chat.ChatModule(),
                new com.jujin.harness.app.profile.ProfileModule(),
                new com.jujin.harness.app.web.EventStreamModule(),
                new DbModule(), new DataModule(),
                new com.jujin.harness.infra.InfraModule(),
                new DiagnosisModule(), new BacktestModule(),
                new com.jujin.harness.app.portfolio.PortfolioModule(), new OpsModule(),
                new com.jujin.harness.app.scheduler.SchedulerModule(),
                new FlowModule(), new HttpModule())) {
            // 容器关闭后这些惰性库可能被 stop 钩子重新打开；测试侧兜底再关一次，
            // 否则 Windows 上 @TempDir 删除会因 SQLite 句柄未释放而失败。
            appDbs = c.get(com.jujin.harness.market.store.db.AppDatabases.class);
            accounts = c.get(com.jujin.harness.market.store.AccountStore.class);
            var registry = c.get(AbilityRegistry.class);
            List<String> ids = registry.all().stream().map(a -> a.id()).sorted().toList();
            System.out.println(">>> registry ids = " + ids);
            System.out.println(">>> extension(Ability) all = "
                + c.extension(Ability.class).all().stream().map(a -> a.id()).sorted().toList());
            assertTrue(ids.contains("diagnosis-history"), "DiagnosisModule contribute 应聚合");
            assertTrue(ids.contains("backtest"), "BacktestModule contribute 应聚合");
            // S4（审计 2026-11-19）：BacktestModule 的 @SubModule(BuiltinStrategyModule)
            // 声明式子模块——内置策略插件必须经它全部注册（1.5.7 曾不排空才改手工 bind，
            // 2.0.0 复验排空正常后回归声明式；SubModuleContributionTest 钉最小对）
            var plugins = c.extension(com.jujin.harness.backtest.plugin.StrategyPlugin.class).all();
            assertEquals(5, plugins.size(),
                "内置策略插件（momentum/value/garp/aigu/aigu2）必须经 @SubModule 注册 — 实际 "
                    + plugins.size() + ": " + plugins);
            // 二次 get：验证单例固化 vs 惰性解析差异
            var again = c.get(AbilityRegistry.class).all().stream().map(a -> a.id()).sorted().toList();
            System.out.println(">>> second get ids = " + again);
            // chat 核心工具面实际数量（文档/CHANGELOG 的硬编码数字以此为准）
            var face = registry.resolve(com.jujin.harness.app.chat.ChatAgent.SPEC,
                Ability.Bindings.of(java.util.Map.of("market",
                    com.jujin.harness.market.Market.CN, "account", "default",
                    "userId", "face-test")));
            System.out.println(">>> chat face size = " + face.tools().size()
                + " names = " + face.tools().stream().map(t -> t.name()).sorted().toList());
            // 文档（AGENTS.md / ChatAgent 注释）写死的核心工具数以此为准：
            // 含默认开启的 web_search/web_fetch；runner 注入的 tool_search/tool_invoke 不计入。
            assertEquals(91, face.tools().size(),
                "chat 核心工具面数量变化了——同步 AGENTS.md 与 ChatAgent 注释: "
                    + face.tools().stream().map(t -> t.name()).sorted().toList());
            var chatNames = face.tools().stream().map(t -> t.name()).toList();
            assertTrue(chatNames.contains("backfill_data"), "深度回填必须进对话工具面");
            assertTrue(chatNames.contains("get_job_status"), "异步进度必须可查询");
            assertTrue(chatNames.contains("screen_fundamentals"), "基本面筛选必须进对话工具面");
            assertTrue(chatNames.contains("batch_valuations"), "批量估值必须进对话工具面");
            assertTrue(chatNames.contains("screen_strategy"), "策略评分筛选必须进对话工具面");
            assertTrue(chatNames.contains("aigu_diagnose"), "AIGU 二次确认必须可调用");
            assertTrue(chatNames.contains("goal_create"), "Goal 建档工具必须进对话面");
            assertTrue(chatNames.contains("goal_update"), "Goal 更新工具必须进对话面");
            assertTrue(chatNames.contains("get_profile"), "画像读取必须进对话面");
            assertTrue(chatNames.contains("update_profile"), "画像保存必须进对话面");
            assertTrue(chatNames.contains("loop_create"), "Loop 创建必须进对话面");
            assertTrue(chatNames.contains("loop_list"), "Loop 列表必须进对话面");
            assertTrue(chatNames.contains("loop_update"), "Loop 修改必须进对话面");
            assertTrue(chatNames.contains("loop_delete"), "Loop 删除必须进对话面");
            assertTrue(chatNames.contains("goal_auto"), "目标自动推进必须进对话面");
            assertTrue(chatNames.contains("task"), "只读子代理 task 必须进对话面");
            assertTrue(chatNames.contains("task_start"), "异步子代理启动必须进对话面");
            assertTrue(chatNames.contains("task_wait"), "异步子代理等待必须进对话面");
            assertTrue(chatNames.contains("task_stop"), "异步子代理停止必须进对话面");
            assertTrue(chatNames.contains("goal_validate"), "目标达成验证必须进对话面");

            var chatRuntime = c.get(com.jujin.harness.agent.tool.ToolRuntime.class);
            var defaultAskScope = new com.jujin.harness.agent.approval.ApprovalScope(
                com.jujin.harness.agent.approval.ApprovalMode.ASK);
            var approvalRequired = face.tools().stream()
                .filter(t -> chatRuntime.preflight(face, t.name(), null, defaultAskScope).decision()
                    == com.jujin.harness.agent.tool.PermissionEngine.Decision.ASK)
                .map(t -> t.name()).sorted().toList();
            System.out.println(">>> chat approval-required = " + approvalRequired);
            assertEquals(List.of("backfill_data", "create_research_task", "delete_research_task",
                    "factor_run", "goal_auto", "goal_validate", "loop_create", "loop_delete",
                    "loop_update", "memory_write"), approvalRequired,
                "默认会话下只保留高风险/不可逆审批（2026-12-24 审批最小化）");

            // D2a：chat 81 工具必须有治理分类；list 中重型/联网工具分类正确。
            var faceByName = face.tools().stream().collect(java.util.stream.Collectors.toMap(
                t -> t.name(), t -> t, (a, b) -> a));
            for (var t : face.tools()) {
                assertNotNull(t.resourceClass(), "缺少 resourceClass: " + t.name());
                assertNotNull(t.sideEffect(), "缺少 sideEffect: " + t.name());
            }
            for (String heavy : List.of("backfill_data", "ensure_data", "refresh_data",
                "batch_analyze", "run_diagnosis", "screen_strategy", "screen_fundamentals",
                "batch_valuations", "aigu_diagnose", "submit_backtest", "submit_calibration")) {
                var found = faceByName.get(heavy);
                if (found == null) {
                    // 不在 chat 面（如 submit_backtest）→ 能力池里必须有且分类正确
                    var pooled = registry.all().stream()
                        .flatMap(a -> a.tools(Ability.Bindings.NONE).stream())
                        .filter(t -> t.name().equals(heavy)).findFirst().orElse(null);
                    if (pooled == null && "refresh_data".equals(heavy)) {
                        continue;   // session 绑定的数据刷新工具：不进 chat 面，Bindings.NONE 不展开
                    }
                    assertNotNull(pooled, "缺少重型工具: " + heavy);
                    assertEquals(com.jujin.harness.agent.tool.ToolDef.ResourceClass.HEAVY,
                        pooled.resourceClass(), heavy);
                } else {
                    assertEquals(com.jujin.harness.agent.tool.ToolDef.ResourceClass.HEAVY,
                        found.resourceClass(), heavy);
                }
            }
            for (String net : List.of("web_search", "web_fetch",
                "search_news", "search_research_reports")) {
                var found = faceByName.get(net);
                assertNotNull(found, "联网工具必须进对话面: " + net);
                assertEquals(com.jujin.harness.agent.tool.ToolDef.ResourceClass.NETWORK,
                    found.resourceClass(), net);
            }

            // 子代理工具面：只读、无递归委派、写工具被 deny
            var subFace = registry.resolve(
                com.jujin.harness.app.chat.subagent.SubagentProfile.SPEC,
                Ability.Bindings.of(java.util.Map.of("market",
                    com.jujin.harness.market.Market.CN, "account", "default",
                    "userId", "sub-face", "sessionId", "sub-face")));
            assertTrue(!subFace.tools().isEmpty(), "子代理工具面不能为空");
            for (var tool : subFace.tools()) {
                assertTrue(tool.readOnly(), "子代理不得暴露写工具: " + tool.name());
            }
            assertTrue(subFace.tools().stream().noneMatch(t -> t.name().equals("task")),
                "子代理不得递归委派");
            assertTrue(subFace.tools().stream().noneMatch(t -> t.name().equals("backfill_data")),
                "写工具必须被 deniedTools 剔除");
        } catch (Exception e) {
            throw new RuntimeException(e);
        } finally {
            if (appDbs != null) appDbs.close();
            if (accounts != null) accounts.closeAccountDbs();
        }
    }
}
