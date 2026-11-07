package com.jujin.harness.data.db;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.file.Files;
import com.jujin.harness.data.DataLayout;

/**
 * 用户库（registry.db）连接管理 — accounts 注册表/验证账本/回测 runs/诊断 FTS。
 * AccountDbManager 同款惯例：懒打开 + 缓存；进程退出统一关闭。
 */
public class UserDatabases {

    private volatile Database registry;

    @Inject
    public UserDatabases() { }

    /** 用户注册库连接（懒打开）。 */
    public Database registry() {
        Database d = registry;
        if (d != null) return d;
        synchronized (this) {
            if (registry == null) {
                try { Files.createDirectories(DataLayout.userDb().getParent()); } catch (Exception ignored) { }
                registry = Database.create(PoolConfig.defaults(
                    "jdbc:sqlite:" + DataLayout.userDb()
                        + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000",
                    "sa", ""));
            }
            return registry;
        }
    }

    public void close() {
        synchronized (this) {
            if (registry != null) {
                try { registry.close(); } catch (Exception ignored) { }
                registry = null;
            }
        }
    }
}
