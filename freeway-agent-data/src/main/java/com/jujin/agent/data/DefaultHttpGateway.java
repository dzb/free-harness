package com.jujin.agent.data;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * {@link HttpGateway} 默认实现——单例、无状态。
 *
 * <p>只持有不可变的共享 {@code HttpClient}(线程安全,连接池并发复用)与不可变的默认重试选项。
 * 没有任何 per-request 可变字段,因此并发调用天然隔离。
 */
public final class DefaultHttpGateway implements HttpGateway {

    private final HttpClient http;
    private final RequestOptions defaults;

    @Inject
    public DefaultHttpGateway(
        @Value("${http.connectTimeoutSec:10}") int connectTimeoutSec,
        @Value("${http.maxAttempts:2}") int maxAttempts,
        @Value("${http.retryBackoffMs:500}") long retryBackoffMs
    ) {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
            .build();
        this.defaults = new RequestOptions(maxAttempts, retryBackoffMs);
    }

    @Override
    public HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return send(request, defaults);
    }

    @Override
    public HttpResponse<String> send(HttpRequest request, RequestOptions options)
        throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= options.maxAttempts(); attempt++) {
            try {
                return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException e) {
                last = e;   // 仅对传输失败(连接/超时/断流)重试;HTTP 状态码由调用方处理
                if (attempt < options.maxAttempts() && options.backoffMillis() > 0) {
                    Thread.sleep(options.backoffMillis());
                }
            }
        }
        throw last;
    }
}
