package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** P0-01：公开同步 Storage API 在服务器线程不执行任何 JDBC，异步 API 确实异步入队。 */
class AdminThreadAffinityTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void sqlSyncApisFailClosedOnServerThreadWithoutJdbc(@TempDir Path dir) {
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        SqlStorage storage = (SqlStorage) plugin.getStorage();
        UUID uuid = UUID.randomUUID();
        String key = "world:1:64:1";
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            long start = System.nanoTime();
            assertFalse(storage.setLastLoot(uuid, key, 12345L), "主线程同步写必须快速失败");
            assertEquals(Storage.ERROR, storage.getLastLoot(uuid, key), "主线程同步读必须返回错误关闭");
            assertFalse(storage.removeChecked(uuid, key).success);
            assertFalse(storage.clearAllChecked().success);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs < 200L, "服务器线程调用必须快速失败，实际 " + elapsedMs + "ms");
            FakeBukkit.scheduler().clear();
            final AtomicReference<Long> value = new AtomicReference<Long>();
            storage.getLastLootAsync(uuid, key, new java.util.function.Consumer<Long>() {
                @Override public void accept(Long v) { value.set(v); }
            });
            FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
            assertNotNull(async, "SQL 异步读必须投递到异步调度队列");
            assertNull(value.get(), "未执行异步任务前不得同步完成 JDBC");
        } finally {
            ServerThreads.restore(previous);
        }
        storage.setLastLoot(uuid, key, 777L);
        assertEquals(777L, storage.getLastLoot(uuid, key));
    }

    @Test
    void resetFailureKeepsFallbackAndRestoresGlobalResetSnapshot(@TempDir Path dir) {
        com.xrsearch.testsupport.TestFixtures.writeLootTable(dir, "civilian",
                com.xrsearch.testsupport.TestFixtures.simpleTable("civilian",
                        org.bukkit.Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        org.bukkit.block.Block block = FakeBukkit.worlds().block(
                FakeBukkit.world("world"), 3, 64, 3, org.bukkit.Material.CHEST);
        com.xrsearch.search.SearchPoint point = plugin.getSearchManager().link(block, "civilian", "");
        assertNotNull(point);
        point.setGlobalResetAt(123456L);
        SqlStorage storage = (SqlStorage) plugin.getStorage();
        storage.close();
        final AtomicReference<Storage.DeleteResult> result = new AtomicReference<Storage.DeleteResult>();
        plugin.getSearchManager().resetTableAsync("civilian", new java.util.function.Consumer<Storage.DeleteResult>() {
            @Override public void accept(Storage.DeleteResult r) { result.set(r); }
        });
        FakeScheduler scheduler = FakeBukkit.scheduler();
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (task.async) task.run();
        }
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (!task.async) task.run();
        }
        assertNotNull(result.get());
        assertFalse(result.get().success, "存储失败必须返回失败结果");
        assertEquals(123456L, point.getGlobalResetAt(), "失败必须恢复 globalResetAt 快照");
    }
}
