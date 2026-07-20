package com.jujin.agent.data;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * 数据层共享 HTTP 传输。
 *
 * <p>单例、线程安全(底层复用一个 JDK {@code HttpClient} 的连接池),且**无状态**——
 * 所有随请求变化的数据(请求体、URL、per-call 读超时挂在 {@link HttpRequest} 上)都作为方法参数传入,
 * 位于各调用线程自己的栈上,因此并发调用之间不会相互污染。传输失败({@code IOException})按配置/覆盖的选项重试。
 *
 * <p>连接超时与重试次数/退避由 app 配置提供者经 {@code @Value} 注入实现类
 * ({@code http.connectTimeoutSec} / {@code http.maxAttempts} / {@code http.retryBackoffMs})。
 */
public interface HttpGateway {

    /** 用默认重试选项发送;响应体按 UTF-8 解码为字符串。 */
    HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException;

    /** 用 per-call 重试选项发送。 */
    HttpResponse<String> send(HttpRequest request, RequestOptions options) throws IOException, InterruptedException;

    /**
     * 不可变的 per-call 选项。
     * <p>注意:per-call 的**读超时**请挂在 {@link HttpRequest#timeout()} 上,不在这里。
     */
    record RequestOptions(int maxAttempts, long backoffMillis) {
        public RequestOptions {
            if (maxAttempts < 1) maxAttempts = 1;
            if (backoffMillis < 0) backoffMillis = 0;
        }
    }
}
