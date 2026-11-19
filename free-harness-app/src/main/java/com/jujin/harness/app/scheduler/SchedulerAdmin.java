package com.jujin.harness.app.scheduler;

import com.jujin.freeway.ioc.Container;

/**
 * 调度管理面 — 手动 trigger 的构造注入宿主。
 *
 * <p>freeway 纪律（2026-11-07 审计）：{@code Container} 不可注入，lambda handler
 * 不得调 static 单例。本类是应用里唯一合法的 Container 落点——由
 * {@code RuntimeHook.start} 交付（框架文档认可的获取途径）落到实例字段，
 * trigger handler 经容器注入本类；不再有静态可变状态与 null 时序窗口补丁。
 */
public final class SchedulerAdmin {

    private volatile Container container;

    /** RuntimeHook.start 交付容器（唯一写入点）。 */
    public void attach(Container c) {
        this.container = c;
    }

    /** 容器是否已就绪（HTTP 先于 hook start 到达时的 503 判据）。 */
    public boolean ready() {
        return container != null;
    }

    /** 触发一次任务（互斥与状态记录语义在 SchedulerModule）。 */
    public void runTask(String name) {
        var c = container;
        if (c == null) throw new IllegalStateException("container not ready");
        SchedulerModule.runTask(name, c);
    }
}
