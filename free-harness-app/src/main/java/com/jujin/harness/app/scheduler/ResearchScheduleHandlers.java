package com.jujin.harness.app.scheduler;

import static com.jujin.harness.market.DataUtils.pathVar;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 自定义研究任务 API — 只做存储层 CRUD；执行器未接入，任务不会自动触发。
 *
 * <p>端点：
 * <ul>
 *   <li>{@code GET /api/scheduler/research-tasks}：任务列表 + 只读任务白名单</li>
 *   <li>{@code POST ...}：创建（name/kind/time/weekdays/params/enabled）</li>
 *   <li>{@code PATCH .../{id}}：部分更新（只改给出的字段）</li>
 *   <li>{@code DELETE .../{id}}：删除</li>
 * </ul>
 */
public final class ResearchScheduleHandlers {

    private ResearchScheduleHandlers() {}

    public static final class ListTasks implements RouteHandler {
        private final ResearchScheduleStore store;
        public ListTasks(@Inject ResearchScheduleStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var tasks = store.list();
            var body = new LinkedHashMap<String, Object>();
            body.put("timezone", "Asia/Shanghai");
            body.put("kinds", ResearchScheduleStore.kinds());
            body.put("count", tasks.size());
            body.put("tasks", tasks);
            body.put("executor", "wired");
            body.put("budget", "brief 工具 30s 超时；正文上限 5 万字符；不调用 LLM");
            body.put("delivery", "报告 /api/reports/{id} + Webhook（未配置则跳过）");
            ctx.sendJson(200, body);
        }
    }

    public static final class CreateTask implements RouteHandler {
        private final ResearchScheduleStore store;
        public CreateTask(@Inject ResearchScheduleStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                ctx.sendJson(200, Map.of("task", store.create(body)));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", "创建任务失败"));
            }
        }
    }

    public static final class UpdateTask implements RouteHandler {
        private final ResearchScheduleStore store;
        public UpdateTask(@Inject ResearchScheduleStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                ctx.sendJson(200, Map.of("task", store.update(id, body)));
            } catch (IllegalArgumentException e) {
                ctx.sendJson(400, Map.of("error", e.getMessage()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", "更新任务失败"));
            }
        }
    }

    public static final class DeleteTask implements RouteHandler {
        private final ResearchScheduleStore store;
        public DeleteTask(@Inject ResearchScheduleStore store) { this.store = store; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "id");
            if (!store.delete(id)) {
                ctx.sendJson(404, Map.of("error", "任务不存在: " + id));
                return;
            }
            ctx.sendJson(200, Map.of("deleted", id));
        }
    }
}
