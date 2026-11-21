package com.jujin.harness.market.http;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * 数据层统一 HTTP 门面 — 全模块唯一 HTTP 出口（替代旧双栈 DataUtils.HTTP / HttpGateway）。
 *
 * <p>单例、无状态、线程安全：只持有不可变的共享 {@link HttpClient}（连接池并发复用）
 * 与默认重试选项；per-request 可变数据（URL/头/读超时/编码/重试覆盖）全部作为参数传入，
 * 并发天然隔离。客户端经 IoC 注入本类；测试/工具可用 {@link #defaultInstance()}。
 *
 * <p>语义约定：
 * <ul>
 *   <li><b>重试</b>：仅对传输失败（IOException：连接/超时/断流）重试；HTTP 状态码由调用方处理
 *       （各源业务语义差异大，门面不替调用方决策）。默认 {@link RequestOptions#DEFAULT}。</li>
 *   <li><b>编码</b>：per-request 指定（腾讯/新浪 GBK、其余 UTF-8），见 {@link RequestOptions#charset}。</li>
 *   <li><b>超时</b>：连接超时按 {@code http.connectTimeoutSec} 配置；读超时挂
 *       {@link HttpRequest#timeout()}（调用方按源设置）。</li>
 *   <li><b>限流</b>：不内置 — 各源限流器（腾讯/东财/HiThink）语义差异大，由客户端在发送前调用。</li>
 * </ul>
 */
public final class HttpClientFacade {

    private final HttpClient http;
    private final RequestOptions defaults;

    @Inject
    public HttpClientFacade(
        @Symbol("${http.connectTimeoutSec:10}") int connectTimeoutSec,
        @Symbol("${http.maxAttempts:2}") int maxAttempts,
        @Symbol("${http.retryBackoffMs:500}") long retryBackoffMs
    ) {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
        this.defaults = new RequestOptions(maxAttempts, retryBackoffMs, Charset.defaultCharset());
    }

    /** 默认配置实例 — 供测试/工具直接 new 客户端时使用（生产走 IoC 注入）。 */
    public static HttpClientFacade defaultInstance() {
        return new HttpClientFacade(10, 2, 500);
    }

    /** GET 便捷方法 — 默认选项，UTF-8 解码。 */
    public HttpResponse<String> get(String url) throws IOException, InterruptedException {
        return get(url, defaults);
    }

    /** GET 便捷方法 — 指定选项（编码/重试）。 */
    public HttpResponse<String> get(String url, RequestOptions options)
            throws IOException, InterruptedException {
        // 读超时由调用方构造 HttpRequest 时指定；get() 便捷方法不设（需要超时控制请用 send()）
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .GET().build();
        return send(req, HttpResponse.BodyHandlers.ofString(options.charset()), options);
    }

    /** 发送任意请求 — 默认选项。 */
    public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return send(request, handler, defaults);
    }

    /** 发送任意请求 — 指定选项。 */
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

    /**
     * 发送请求并给**整个交换**（含响应体读完）设置墙钟超时。
     *
     * <p>JDK 的 {@code HttpRequest.timeout} 只约束到响应头；服务端发完头后**卡住响应体**
     * 时调用方会永久挂起（2026-11-21 实测 TickFlow 大响应偶发：头 0.8s 到、body 卡 40s+，
     * 深补线程整条卡死）。这里用 sendAsync + get(timeout) 给 body 也上闸。
     */
    public <T> HttpResponse<T> sendWithTimeout(HttpRequest request,
                                               HttpResponse.BodyHandler<T> handler,
                                               java.time.Duration timeout)
            throws IOException, InterruptedException {
        var future = http.sendAsync(request, handler);
        try {
            return future.get(Math.max(1, timeout.toMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            future.cancel(true);
            throw new IOException("response body timeout after " + timeout.toSeconds() + "s");
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof RuntimeException re) throw re;
            throw new IOException(cause != null ? cause.getMessage() : "request failed", cause);
        }
    }

    /**
     * 不可变的 per-request 选项。
     *
     * @param maxAttempts   最大尝试次数（≥1）
     * @param backoffMillis 重试退避（ms）
     * @param charset       响应体解码字符集
     */
    public record RequestOptions(int maxAttempts, long backoffMillis, Charset charset) {
        public RequestOptions {
            if (maxAttempts < 1) maxAttempts = 1;
            if (backoffMillis < 0) backoffMillis = 0;
            if (charset == null) charset = StandardCharsets.UTF_8;
        }

        /** 默认：重试 2 次 + 500ms 退避 + UTF-8。 */
        public static final RequestOptions DEFAULT =
            new RequestOptions(2, 500, StandardCharsets.UTF_8);

        /** 不重试 + 指定编码（敏感请求/确定性源）。 */
        public static RequestOptions once(Charset charset) {
            return new RequestOptions(1, 0, charset);
        }
    }
}
