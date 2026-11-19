package com.jujin.harness.app.web;

import com.jujin.freeway.http.sse.SseEmitter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * SSE 连接表单一所有者（审计 2026-11-19 F3）——此前 {@code AppModule.CONNECTED}
 * 是静态可变列表：无生命周期所有者、容器 stop 不清理、同 JVM 多容器互染。
 * 本类是 IoC singleton：{@code /api/events/stream} 的连接注册/移除与
 * EventBus→SSE 广播都经这里。
 */
public final class SseHub {

    private static final Logger LOG = LoggerFactory.getLogger(SseHub.class);

    private final List<SseEmitter> connected = new CopyOnWriteArrayList<>();

    /** 注册新连接（SSE 路由 handler 接入时）。 */
    public void add(SseEmitter emitter) {
        connected.add(emitter);
    }

    /** 移除连接（断开/异常时）。 */
    public void remove(SseEmitter emitter) {
        connected.remove(emitter);
    }

    /** 当前连接数（健康/观测面）。 */
    public int size() {
        return connected.size();
    }

    /** 广播一条 SSE 消息给所有在线连接；发送失败的连接即移除。 */
    public void broadcast(String sse) {
        for (var emitter : connected) {
            try {
                emitter.send(sse);
            } catch (Exception e) {
                connected.remove(emitter);
            }
        }
        if (!connected.isEmpty()) {
            LOG.debug("SSE broadcast -> {} clients", connected.size());
        }
    }
}
