package com.jujin.harness.market.store.db;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 事务竞争识别（2026-11-23 评分残缺事故）：文案/因果链/计数。 */
class DbContentionTest {

    @Test
    void matchesFreewayCrossThreadGuard() {
        var e = new RuntimeException(
            "Another thread holds an active transaction on this Database, and DB calls "
                + "from other threads are rejected while it runs");
        assertTrue(DbContention.matches(e));
    }

    @Test
    void matchesCauseChain() {
        var root = new IllegalStateException("database is locked");
        var wrapped = new RuntimeException("query failed", root);
        assertTrue(DbContention.matches(wrapped), "must walk causes");
    }

    @Test
    void matchesSqliteBusy() {
        assertTrue(DbContention.matches(new RuntimeException("[SQLITE_BUSY] database busy")));
    }

    @Test
    void ordinaryFailuresDoNotCount() {
        assertFalse(DbContention.matches(new RuntimeException("no such table: kline_daily")));
        assertFalse(DbContention.matches(new RuntimeException("disk I/O error")));
        assertFalse(DbContention.matches(new RuntimeException((String) null)));
        assertFalse(DbContention.matches(null));
    }

    @Test
    void recordIncrementsProcessCounter() {
        long before = DbContention.count();
        DbContention.record();
        DbContention.record();
        assertEquals(before + 2, DbContention.count());
        assertEquals(DbContention.count(), com.jujin.harness.market.store.KLineStore.dbRejectionCount(),
            "KLineStore.dbRejectionCount 是同一进程计数的便捷入口");
    }
}
