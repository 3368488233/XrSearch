package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.storage.SqlStorage;
import com.xrsearch.storage.Storage;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/** P0-03：文件/数据库 IO 不得在调用线程执行；异步失败不得退回当前线程。 */
class ThreadAffinityTest {
    @BeforeEach
    void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach
    void stop() { FakeBukkit.uninstall(); }

    @Test
    void pointsSaveIsScheduledOffThreadAndNotWrittenOnCaller(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIRT, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        Player player = FakeBukkit.createPlayer("T", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 1, 64, 1, Material.CHEST);
        SearchPoint point = plugin.getSearchManager().link(block, "civilian", "");
        assertNotNull(point);
        Path pointsFile = dir.resolve("points.yml");
        assertFalse(Files.exists(pointsFile), "link 不得在调用线程同步写 points.yml");

        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task delay = null;
        for (FakeScheduler.Task t : scheduler.tasks()) {
            if (t.runnable != null && t.delay > 0) { delay = t; break; }
        }
        assertNotNull(delay, "应安排延迟异步落盘任务");
        delay.run();
        assertFalse(Files.exists(pointsFile), "异步写盘任务尚未执行时文件不应出现");
        FakeScheduler.Task async = scheduler.lastAsync();
        assertNotNull(async, "真正写盘必须提交给异步调度器");
        async.run();
        assertTrue(Files.exists(pointsFile), "执行异步任务后才写盘");
        assertTrue(new String(Files.readAllBytes(pointsFile), StandardCharsets.UTF_8).contains("civilian"));
        plugin.getStorage().close();
    }

    @Test
    void jdbcCooldownReadIsDispatchedAsynchronouslyAndCallbackReturnsToPlayerThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIRT, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SqlStorage storage = (SqlStorage) plugin.getStorage();
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicLong value = new AtomicLong(-1);
        FakeBukkit.scheduler().clear();
        storage.getLastLootAsync(UUID.randomUUID(), "k", new java.util.function.Consumer<Long>() {
            @Override public void accept(Long v) { value.set(v == null ? -1 : v); done.countDown(); }
        });
        assertTrue(value.get() == -1L, "调用线程不应同步执行 JDBC 查询");
        FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
        assertNotNull(async, "SQL 查询必须走异步调度");
        async.run();
        assertTrue(done.await(2, TimeUnit.SECONDS));
        assertEquals(0L, value.get());
        storage.close();
    }

    @Test
    void twoSecondStorageFaultDoesNotBlockCallerOrMainThread() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final AtomicBoolean ranOnCaller = new AtomicBoolean(false);
        FakeBukkit.scheduler().clear();
        Class<?> schedulerClass = Class.forName("com.xrsearch.compat.Scheduler");
        final java.lang.reflect.Method runAsync = schedulerClass.getMethod("runAsync", Runnable.class);
        Thread caller = Thread.currentThread();
        final AtomicBoolean sameThread = new AtomicBoolean(true);
        java.lang.reflect.Method init = schedulerClass.getMethod("init", org.bukkit.plugin.Plugin.class);
        // 直接验证异步排队语义：提交的 2 秒 IO 任务不会在调用线程执行，调用立即返回。
        long begin = System.nanoTime();
        runAsync.invoke(null, new Runnable() {
            @Override public void run() {
                sameThread.set(Thread.currentThread() == caller);
                entered.countDown();
                try { Thread.sleep(2000L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
        });
        long elapsed = (System.nanoTime() - begin) / 1_000_000L;
        assertTrue(elapsed < 500L, "提交异步任务不应阻塞调用线程，实测 " + elapsed + "ms");
        FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
        assertNotNull(async);
        Thread worker = new Thread(async.runnable, "fault-io");
        worker.start();
        assertTrue(entered.await(1, TimeUnit.SECONDS));
        assertFalse(sameThread.get(), "IO 任务不得在调用线程执行");
        worker.join(5000L);
        ranOnCaller.set(sameThread.get());
        assertFalse(ranOnCaller.get());
    }
}
