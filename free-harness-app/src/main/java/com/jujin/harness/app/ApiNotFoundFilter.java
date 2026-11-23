package com.jujin.harness.app;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.filter.HttpFilter;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.route.RouteIndex;
import com.jujin.freeway.ioc.Container;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code /api/**} 未命中兜底 —— 返回 JSON 404，**不让请求落到 SPA fallback**。
 *
 * <p><b>为什么需要</b>（2026-11-21 实机）：静态挂载开了 {@code withSpaFallback(true)}，
 * 路由链没命中且路径末段不含 {@code .} 时会把 {@code index.html} 当 <b>200</b> 返回。
 * 对前端深链（{@code /chat}）这是对的；对 API 路径是灾难——前端 {@code res.json()}
 * 拿到 HTML 解析失败，界面上表现成"没有数据"，而不是一个响亮的错误。
 * <b>诊断历史页整个接口 404 了很久没人发现</b>，就是这个机制。
 *
 * <p><b>为什么是过滤器而不是通配路由</b>：框架的路由 trie 禁止在已有字面量子节点的
 * 节点下注册通配参数（{@code /api/{path:.*}} 会直接启动失败）。过滤器包在静态挂载
 * 与路由分发之外，可以在任何分发发生前用 {@link RouteIndex#methods(String)} 判断
 * "这条路径是否有任何方法注册过"：
 * <ul>
 *   <li>一个方法都没注册 → 无论怎么分发都只会拿到 SPA 的 HTML（或 404 文本）→ 直接 JSON 404</li>
 *   <li>注册过但方法不对 → 交给服务器出 405 + Allow（这是正确的语义，不要抢）</li>
 * </ul>
 *
 * <p>只对 {@code /api/} 前缀生效；其余路径（前端深链、静态资源）原样放行。
 */
public final class ApiNotFoundFilter implements HttpFilter {

    private final Container container;
    /** 懒取并缓存：部分容器（单测只装载部分模块）没有 HttpModule，取不到就直通。 */
    private volatile RouteIndex routes;

    public ApiNotFoundFilter(Container container) {
        this.container = container;
    }

    private RouteIndex routes() {
        RouteIndex local = routes;
        if (local != null) return local;
        try {
            local = container.get(RouteIndex.class);
            routes = local;
        } catch (RuntimeException noHttpModule) {
            return null;   // 没有 HTTP 模块的容器：没有分发可拦，原样放行
        }
        return local;
    }

    @Override
    public void doFilter(HttpExchange ctx, RouteHandler next) throws Exception {
        String path = ctx.path();
        RouteIndex index = path != null && path.startsWith("/api/") ? routes() : null;
        if (index != null && index.methods(path).isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("error", "未知接口");
            body.put("method", ctx.method());
            body.put("path", path);
            body.put("hint", "该路径不在路由表中；GET /api/routes 可查全部已注册路由");
            ctx.sendJson(404, body);
            return;
        }
        next.handle(ctx);
    }
}
