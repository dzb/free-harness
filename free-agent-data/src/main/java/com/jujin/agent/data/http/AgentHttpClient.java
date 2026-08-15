package com.jujin.agent.data.http;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Value;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;

/**
 * {@link HttpRequester} 默认实现 — 单例、无状态、线程安全。
 *
 * <p>只持有不可变的共享 {@link HttpClient}（连接池并发复用）与默认重试选项。
 * per-request 可变数据（URL/头/读超时/编码/重试覆盖）全部作为参数传入，并发天然隔离。
 */
public final class AgentHttpClient implements HttpRequester {

    private final HttpClient http;
    private final RequestOptions defaults;

    @Inject
    public AgentHttpClient(
        @Value("${http.connectTimeoutSec:10}") int connectTimeoutSec,
        @Value("${http.maxAttempts:2}") int maxAttempts,
        @Value("${http.retryBackoffMs:500}") long retryBackoffMs
    ) {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
        this.defaults = new RequestOptions(maxAttempts, retryBackoffMs, Charset.defaultCharset());
    }

    /** 默认配置实例 — 供测试/工具直接 new 客户端时使用（生产走 IoC 注入）。 */
    public static AgentHttpClient defaultInstance() {
        return new AgentHttpClient(10, 2, 500);
    }

    @Override
    public HttpResponse<String> get(String url) throws IOException, InterruptedException {
        return get(url, defaults);
    }

    @Override
    public HttpResponse<String> get(String url, RequestOptions options)
            throws IOException, InterruptedException {
        // 读超时由调用方构造 HttpRequest 时指定；get() 便捷方法不设（需要超时控制请用 send()）
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .GET().build();
        return send(req, HttpResponse.BodyHandlers.ofString(options.charset()), options);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return send(request, handler, defaults);
    }

    @Override
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                                    RequestOptions options) throws IOException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= options.maxAttempts(); attempt++) {
            try {
                return http.send(request, handler);
            } catch (IOException e) {
                last = e;   // 仅对传输失败（连接/超时/断流）重试；HTTP 状态码由调用方处理
                if (attempt < options.maxAttempts() && options.backoffMillis() > 0) {
                    Thread.sleep(options.backoffMillis());
                }
            }
        }
        throw last;
    }
}
