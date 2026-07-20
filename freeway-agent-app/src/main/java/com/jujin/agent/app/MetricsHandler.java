package com.jujin.agent.app;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

/**
 * Handler for the /api/metrics endpoint — exposes aggregated system metrics.
 */
public final class MetricsHandler implements RouteHandler {

    private final MetricsCollector metrics;

    public MetricsHandler(@Inject MetricsCollector metrics) {
        this.metrics = metrics;
    }

    @Override
    public void handle(HttpContext ctx) throws Exception {
        ctx.sendJson(200, metrics.report());
    }
}
