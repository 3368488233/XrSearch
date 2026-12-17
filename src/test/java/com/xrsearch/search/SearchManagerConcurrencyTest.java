package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.storage.SqlStorage;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 并发回归：旧实现先 remove(session) 再 remove(pointLock)，中间窗口会让旧会话
 * 把同一玩家新会话刚抢到的点位锁删掉，导致同一容器出现双开会话。
 * 这里用双线程屏障反复触发 removeSession 与 startSearch 的交错，验证：
 * - 新会话创建成功时点位锁必然存在且归属新玩家；
 * - 新会话创建失败时不会残留孤儿锁；
 * - 清理完成后点位锁必然释放。
 */
class SearchManagerConcurrencyTest {

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void reset() {
        FakeBukkit.scheduler().clear();
        FakeBukkit.clearEvents();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, UUID> locksOf(SearchManager manager) throws Exception {
        Object registry = TestFixtures.getField(SearchManager.class, manager, "pointLocks");
        Field locks = registry.getClass().getDeclaredField("locks");
        locks.setAccessible(true);
        return (Map<String, UUID>) locks.get(registry);
    }

    private static SettingsSnapshot snapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.defaultSearchMillis = 100L;
                settings.slotProgressEnabled = false;
                settings.progressDisplay = "NONE";
                settings.cancelMoveDistance = 0.0D;
            }
        });
    }

    @Test
    void remainingQueryDoesNotBlockMainThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Loader", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 20, 64, 0, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        // SqlStorage.getLastLootAsync 必须把 JDBC 查询投递到异步任务；调用线程立即返回，
        // 不能像旧实现那样在 remaining() 主线程路径同步等数据库。
        long begin = System.nanoTime();
        assertTrue(manager.startSearch(player, point), "异步路径应先受理请求");
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000L;
        assertTrue(elapsedMs < 1000L, "startSearch 不应等待 JDBC，实测 " + elapsedMs + "ms");
        assertNull(manager.getSession(player), "异步查询完成前不应创建会话（主线程未阻塞等待）");

        FakeScheduler.Task queryTask = FakeBukkit.scheduler().lastAsync();
        assertNotNull(queryTask, "必须通过异步调度器投递冷却查询");
        // 在独立线程模拟真实异步线程执行查询；回调应使用 Scheduler.runFor(player, ...) 切回。
        Thread worker = new Thread(queryTask.runnable, "xrs-async-query");
        worker.start();
        worker.join(5000L);
        assertFalse(worker.isAlive(), "异步查询任务不应卡死");
        assertNull(manager.getSession(player), "回调切回玩家线程前不应直接开会话");

        FakeScheduler.Task regionTask = FakeBukkit.scheduler().lastSync();
        assertNotNull(regionTask, "回调必须通过 Scheduler.runFor 安排到玩家区域线程");
        regionTask.run();
        assertNotNull(manager.getSession(player), "区域线程回调完成后会话应已打开");
        manager.removeSession(player, manager.getSession(player));
        assertNull(manager.getSession(player));
        plugin.getStorage().close();
    }

    @Test
    void concurrentMarkLootedBatchesIntoAtMostFiveJdbcRoundTrips(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, snapshot());
        plugin.getLootManager().loadAll();
        final SearchManager manager = plugin.getSearchManager();
        final Player player = FakeBukkit.createPlayer("Batch", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 30, 64, 0, Material.CHEST);
        final SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        final SqlStorage storage = (SqlStorage) plugin.getStorage();
        FakeBukkit.scheduler().clear();

        final int calls = 100;
        final CountDownLatch go = new CountDownLatch(1);
        final AtomicInteger failures = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            for (int i = 0; i < calls; i++) {
                pool.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            go.await(5, TimeUnit.SECONDS);
                            manager.markLooted(point, player);
                        } catch (Throwable failure) {
                            failures.incrementAndGet();
                        }
                    }
                });
            }
            go.countDown();
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
        assertEquals(0, failures.get());

        // 合并队列在满 100 条时排一个异步刷盘任务；100 次同键写入合并成一次 MERGE 往返。
        List<FakeScheduler.Task> tasks = FakeBukkit.scheduler().tasks();
        int ran = 0;
        for (FakeScheduler.Task task : tasks) {
            if (task.async && task.runnable != null) {
                task.run();
                ran++;
            }
        }
        assertTrue(ran >= 1, "满 100 条应触发异步批量刷盘");
        java.util.concurrent.atomic.AtomicInteger batches = (java.util.concurrent.atomic.AtomicInteger)
                TestFixtures.getField(SqlStorage.class, storage, "batchFlushCount");
        assertTrue(batches.get() >= 1, "必须实际执行 executeBatch");
        assertTrue(batches.get() <= 5, "100 次 markLooted 的实际 JDBC 往返应 ≤5，实测 " + batches.get());
        long stored = storage.getLastLoot(player.getUniqueId(), point.key());
        assertTrue(stored > 0L, "批量刷盘后数据库应有最新冷却时间");
        assertTrue(FakeBukkit.scheduler().tasks().size() >= tasks.size());
        storage.close();
    }

    @Test
    void oldSessionCleanupCannotDropNewSessionPointLock(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player playerA = FakeBukkit.createPlayer("Alice", "world");
        Player playerB = FakeBukkit.createPlayer("Bob", "world");
        PlayerState stateA = FakeBukkit.state(playerA);
        PlayerState stateB = FakeBukkit.state(playerB);

        int iterations = 120;
        for (int i = 0; i < iterations; i++) {
            Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 100 + i, 64, 0, Material.CHEST);
            SearchPoint point = manager.link(block, "civilian", "");
            assertNotNull(point);
            assertTrue(manager.startSearch(playerA, point), "初始会话应创建成功 #" + i);
            final SearchSession oldSession = manager.getSession(playerA);
            assertNotNull(oldSession);

            final CountDownLatch ready = new CountDownLatch(2);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicBoolean newStarted = new AtomicBoolean(false);
            Thread cleanup = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        go.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    manager.removeSession(playerA, oldSession);
                }
            }, "xrs-cleanup-" + i);
            Thread starter = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        go.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    newStarted.set(manager.startSearch(playerB, point));
                }
            }, "xrs-start-" + i);
            cleanup.start();
            starter.start();
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            go.countDown();
            cleanup.join(3000L);
            starter.join(3000L);
            assertFalse(cleanup.isAlive() || starter.isAlive(), "线程不应卡死");

            Map<String, UUID> locks = locksOf(manager);
            if (newStarted.get()) {
                assertTrue(manager.getSession(playerB) != null, "新会话应已登记 #" + i);
                assertEquals(playerB.getUniqueId(), locks.get(point.key()),
                        "新会话成功时点位锁必须归属 Bob（不能被旧会话清理误删）#" + i);
                manager.removeSession(playerB, manager.getSession(playerB));
            } else {
                assertNull(manager.getSession(playerB), "未创建成功时不应登记新会话 #" + i);
                assertNull(locks.get(point.key()), "创建失败时不应残留孤儿锁 #" + i);
            }
            assertFalse(manager.getSession(playerA) != null && manager.getSession(playerA) != oldSession
                    && stateA.openInventory == null && !newStarted.get(), "状态一致性");
            // 清掉可能残留的 A 会话
            manager.removeSession(playerA, oldSession);
            assertNull(locks.get(point.key()), "全部清理后点位锁必须释放 #" + i);
        }
    }

    @Test
    void samePlayerReopenDuringOldCleanupKeepsLock(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Carol", "world");
        int iterations = 80;
        int startedCount = 0;
        for (int i = 0; i < iterations; i++) {
            Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 500 + i, 64, 0, Material.CHEST);
            SearchPoint point = manager.link(block, "civilian", "");
            assertNotNull(point);
            assertTrue(manager.startSearch(player, point));
            final SearchSession oldSession = manager.getSession(player);
            final CountDownLatch go = new CountDownLatch(1);
            final CountDownLatch ready = new CountDownLatch(2);
            final AtomicBoolean started = new AtomicBoolean(false);
            Thread cleanup = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    manager.removeSession(player, oldSession);
                }
            });
            Thread starter = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    started.set(manager.startSearch(player, point));
                }
            });
            cleanup.start();
            starter.start();
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            go.countDown();
            cleanup.join(3000L);
            starter.join(3000L);
            Map<String, UUID> locks = locksOf(manager);
            SearchSession current = manager.getSession(player);
            if (started.get()) {
                startedCount++;
                assertNotNull(current);
                assertNotSame(oldSession, current);
                assertEquals(player.getUniqueId(), locks.get(point.key()),
                        "同一玩家重开成功时锁必须归属该玩家，旧清理不能误删 #" + i);
                manager.removeSession(player, current);
            } else {
                assertNull(current, "未创建成功时不应有会话 #" + i);
                assertNull(locks.get(point.key()), "未创建成功时不应有锁 #" + i);
            }
        }
        assertTrue(startedCount > 0, "至少应出现若干次重开成功，验证到真实交错");
    }
}
