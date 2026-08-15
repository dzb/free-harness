package com.jujin.agent.data.http;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * 数据层统一 HTTP 门面 — 全模块唯一 HTTP 出口（替代旧双栈 DataUtils.HTTP / HttpGateway）。
 *
 * <p>语义约定：
 * <ul>
 *   <li><b>重试</b>：仅对传输失败（IOException：连接/超时/断流）重试；HTTP 状态码由调用方处理
 *       （各源业务语义差异大，网关不替调用方决策）。默认 {@link RequestOptions#DEFAULT}。</li>
 *   <li><b>编码</b>：per-request 指定（腾讯/新浪 GBK、其余 UTF-8），不再强制 UTF-8。</li>
 *   <li><b>超时</b>：连接超时由实现按 {@code http.connectTimeoutSec} 配置；读超时挂
 *       {@link HttpRequest#timeout()}（调用方按源设置）。</li>
 *   <li><b>限流</b>：不内置 — 各源限流器（腾讯/东财/Mootdx）语义差异大，由客户端在发送前调用。</li>
 * </ul>
 */
public interface HttpRequester {

    /** GET 便捷方法 — 默认选项，UTF-8 解码。 */
    HttpResponse<String> get(String url) throws IOException, InterruptedException;

    /** GET 便捷方法 — 指定选项（编码/重试）。 */
    HttpResponse<String> get(String url, RequestOptions options) throws IOException, InterruptedException;

    /** 发送任意请求 — 默认选项。 */
    <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler)
        throws IOException, InterruptedException;

    /** 发送任意请求 — 指定选项。 */
    <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler,
                             RequestOptions options) throws IOException, InterruptedException;

    /**
     * 不可变的 per-request 选项。
     *
     * @param maxAttempts   最大尝试次数（≥1）
     * @param backoffMillis 重试退避（ms）
     * @param charset       响应体解码字符集
     */
    record RequestOptions(int maxAttempts, long backoffMillis, Charset charset) {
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
