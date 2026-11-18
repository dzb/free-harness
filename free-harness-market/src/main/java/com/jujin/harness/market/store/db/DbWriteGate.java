package com.jujin.harness.market.store.db;

import java.util.concurrent.locks.ReentrantLock;

/**
 * 进程级 SQLite 单写闸门 — 同一库文件上所有 store 的写路径共用一把锁（审计 F-22）。
 *
 * <p>SQLite 库级单写者；旧实现只有 {@link KLineStore} 在用户态排队，
 * 基本面/因子/事件/指数表的批量写与 K 线大事务直接相撞，连接在
 * busy_timeout(60s) 内借占连接池（maxSize=10，borrow 超时 10s）→ 高峰期读请求
 * 拿不到连接报 borrow timeout。用户态先排队，等待线程不占连接。
 *
 * <p>可重入：{@link KLineStore#transactional} 等复合写在其临界区内调用其它 store 安全。
 */
public final class DbWriteGate {

    private DbWriteGate() {}

    public static final ReentrantLock LOCK = new ReentrantLock();

    public static void run(Runnable work) {
        LOCK.lock();
        try {
            work.run();
        } finally {
            LOCK.unlock();
        }
    }
}
