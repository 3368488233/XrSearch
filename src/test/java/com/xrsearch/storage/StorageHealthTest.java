package com.xrsearch.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 存储降级/恢复的状态机：降级原因可见，恢复后必须彻底清空。 */
class StorageHealthTest {

    @Test
    void degradedStatusContainsActionableReason() {
        StorageHealth health = new StorageHealth();
        health.markHealthy();
        assertEquals("H2", health.status("H2"));
        assertFalse(health.isDegraded());

        health.markDegraded("连接被拒绝");
        assertTrue(health.isDegraded());
        assertEquals("连接被拒绝", health.reason());
        assertEquals("YAML（已降级：连接被拒绝）", health.status("YAML"));
    }

    @Test
    void recoveryClearsReasonAndEmptyReasonFallsBack() {
        StorageHealth health = new StorageHealth();
        health.markDegraded("  ");
        assertEquals("数据库未就绪", health.reason());
        health.markHealthy();
        assertFalse(health.isDegraded());
        assertEquals("MySQL", health.status("MySQL"));
    }
}