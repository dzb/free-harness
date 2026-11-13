package com.jujin.harness.app;

import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.AppRuntimeDescription;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.http.route.RouteIndex;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeDescription;

import java.util.List;

/**
 * 运行时描述服务 — freeway 2.0.0 agentic API（{@code describe()} 家族）的 free-harness 暴露面。
 *
 * <p>消费三个机器可读快照（全部元数据：不含服务实例、不含配置值、不实例化惰性服务）：
 * <ul>
 *   <li>{@link AppRuntimeDescription} — 状态 / profiles / 配置键名（不含值，不泄密）/ 容器组合</li>
 *   <li>{@link RuntimeDescription} — 模块树 / binding 的 type-id-scope / 扩展点贡献序</li>
 *   <li>{@code HttpServer.routeDescriptions()} — 全部路由的 method+path 身份</li>
 * </ul>
 *
 * <p>取代「解析启动日志」——agent（与 F2 AgentView）据此回答"这个系统由什么组成、
 * 装配是否如期"，零反射、零隐藏状态。交付走 SchedulerAdmin 同款模式：
 * hook 交付 Container，main 在 start 返回后交付 AppRuntime。
 */
public final class RuntimeInfoService {

    private volatile Container container;
    private volatile AppRuntime runtime;

    /** RuntimeHook.start 交付容器（唯一写入口之一）。 */
    public void attach(Container c) {
        this.container = c;
    }

    /** AgentApp.main 在 start 返回后交付运行时（唯一写入口之一）。 */
    public void attachRuntime(AppRuntime rt) {
        this.runtime = rt;
    }

    /** 应用级描述：状态 / profiles / 配置键名 / 容器组合。 */
    public AppRuntimeDescription appDescription() {
        return requireRuntime().describe();
    }

    /** 容器组合描述：模块树 / bindings / 扩展点贡献。 */
    public RuntimeDescription containerDescription() {
        return requireContainer().describe();
    }

    /** 已注册路由身份（method+path，声明序）。 */
    public List<RouteIndex.RouteDescription> routes() {
        return requireContainer().get(HttpServer.class).routeDescriptions();
    }

    private Container requireContainer() {
        Container c = container;
        if (c == null) throw new IllegalStateException("RuntimeInfoService 尚未 attach 容器");
        return c;
    }

    private AppRuntime requireRuntime() {
        AppRuntime rt = runtime;
        if (rt == null) throw new IllegalStateException("RuntimeInfoService 尚未 attach 运行时");
        return rt;
    }
}
