package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.search.SearchPoint;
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

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-01：阻塞/计数 JDBC 代理断言所有命令与公开同步 Storage API 不在服务器线程执行 JDBC；
 * 异步 JDBC 只运行在专用 XrSearch-JDBC-* 线程，慢数据库注入下调度入口仍 < 50ms。
 */
class JdbcExecutorAffinityTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    private static final class JdbcProbe {
        final List<String> threads = new CopyOnWriteArrayList<String>();
        final AtomicInteger executes = new AtomicInteger();
        volatile long slowMillis = 0L;

        void record(String method) {
            executes.incrementAndGet();
            threads.add(Thread.currentThread().getName());
            long sleep = slowMillis;
            if (sleep > 0L) {
                try { Thread.sleep(sleep); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void installProxies(SqlStorage storage, final JdbcProbe probe) throws Exception {
        java.lang.reflect.Field field = SqlStorage.class.getDeclaredField("pool");
        field.setAccessible(true);
        Deque<Connection> pool = (Deque<Connection>) field.get(storage);
        Deque<Connection> wrapped = new ArrayDeque<Connection>();
        synchronized (pool) {
            for (Connection real : pool) {
                wrapped.addLast(wrapConnection(real, probe));
            }
            pool.clear();
            pool.addAll(wrapped);
        }
        assertFalse(wrapped.isEmpty(), "H2 连接池应已预热至少一个连接");
    }

    private static Connection wrapConnection(final Connection real, final JdbcProbe probe) {
        return (Connection) Proxy.newProxyInstance(JdbcExecutorAffinityTest.class.getClassLoader(),
                new Class<?>[]{Connection.class}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        try {
                            Object result = method.invoke(real, args);
                            if (result instanceof PreparedStatement) {
                                return wrapStatement((Statement) result, probe);
                            }
                            if (result instanceof Statement) {
                                return wrapStatement((Statement) result, probe);
                            }
                            return result;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    }
                });
    }

    private static Statement wrapStatement(final Statement real, final JdbcProbe probe) {
        Class<?> iface = real instanceof PreparedStatement ? PreparedStatement.class : Statement.class;
        return (Statement) Proxy.newProxyInstance(JdbcExecutorAffinityTest.class.getClassLoader(),
                new Class<?>[]{iface}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String name = method.getName();
                        if (name.startsWith("execute")) {
                            probe.record(name);
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    }
                });
    }

    @Test
    void commandsAndSyncStorageApiNeverRunJdbcOnServerThreadAndSlowJdbcDoesNotBlockTick(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        XrSearchContext context = plugin;
        SqlStorage storage = (SqlStorage) plugin.getStorage();
        JdbcProbe probe = new JdbcProbe();
        installProxies(storage, probe);

        final UUID uuid = UUID.randomUUID();
        final String key = "world:7:64:7";
        final SearchPoint point = context.getSearchManager().link(
                FakeBukkit.worlds().block(FakeBukkit.world("world"), 7, 64, 7, Material.CHEST),
                "civilian", "");
        assertNotNull(point);
        final java.util.List<String> replies = new CopyOnWriteArrayList<String>();
        org.bukkit.command.CommandSender sender = (org.bukkit.command.CommandSender) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{org.bukkit.command.CommandSender.class},
                new InvocationHandler() {
                    @Override public Object invoke(Object p, Method m, Object[] a) {
                        if ("hasPermission".equals(m.getName())) return Boolean.TRUE;
                        if ("sendMessage".equals(m.getName()) && a != null && a.length > 0) {
                            replies.add(String.valueOf(a[0]));
                        }
                        if ("hashCode".equals(m.getName())) return Integer.valueOf(1);
                        if ("equals".equals(m.getName())) return Boolean.valueOf(p == a[0]);
                        return null;
                    }
                });
        final com.xrsearch.command.XrCommand command = new com.xrsearch.command.XrCommand(context);
        // 预热一次完整命令/调度类加载，避免 JIT/类加载把首次命令入口耗时误判成 JDBC 阻塞。
        command.onCommand(sender, null, "xrs", new String[]{"reset", "civilian"});
        final List<FakeScheduler.Task> warmupTasks = FakeBukkit.scheduler().tasks();
        Thread warmup = new Thread(new Runnable() {
            @Override public void run() {
                for (FakeScheduler.Task task : warmupTasks) {
                    if (!task.cancelled) task.run();
                }
            }
        }, "xrs-test-warmup");
        warmup.start();
        warmup.join(5000L);
        FakeBukkit.scheduler().clear();
        int baseline = probe.executes.get();
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            long start = System.nanoTime();
            assertFalse(storage.setLastLoot(uuid, key, 123L), "主线程同步写必须失败关闭");
            assertEquals(Storage.ERROR, storage.getLastLoot(uuid, key), "主线程同步读必须失败关闭");
            storage.remove(uuid, key);
            assertEquals(0, storage.removePointsChecked(java.util.Collections.singletonList(key)).affected,
                    "主线程同步点位删除必须失败关闭");
            assertEquals(baseline, probe.executes.get(), "公开同步 Storage API 在服务器线程不得执行任何 JDBC");
            assertTrue((System.nanoTime() - start) / 1_000_000L < 200L, "失败关闭必须快速");

            // 命令路径：/xrs reset 在服务器线程只能入队，不能直接调用 JDBC。
            long cmdStart = System.nanoTime();
            command.onCommand(sender, null, "xrs", new String[]{"reset", "civilian"});
            long cmdElapsed = (System.nanoTime() - cmdStart) / 1_000_000L;
            assertTrue(cmdElapsed < 50L, "命令主线程入口必须 < 50ms，实际 " + cmdElapsed + "ms");
            assertEquals(baseline, probe.executes.get(), "命令调度阶段不得在服务器线程执行 JDBC");

            // 慢数据库注入：异步查询 120ms，调度入口仍必须 < 50ms 立即返回。
            probe.slowMillis = 120L;
            final AtomicInteger callbackCount = new AtomicInteger();
            long schedStart = System.nanoTime();
            storage.getLastLootAsync(uuid, key, new java.util.function.Consumer<Long>() {
                @Override public void accept(Long value) { callbackCount.incrementAndGet(); }
            });
            long schedElapsed = (System.nanoTime() - schedStart) / 1_000_000L;
            assertTrue(schedElapsed < 50L, "慢库异步入口必须 < 50ms，实际 " + schedElapsed + "ms");
        } finally {
            ServerThreads.restore(previous);
        }

        // 在后台线程推进 FakeScheduler 任务，JDBC 实际只在 XrSearch-JDBC-* 线程执行。
        FakeScheduler scheduler = FakeBukkit.scheduler();
        List<FakeScheduler.Task> snapshot = scheduler.tasks();
        final List<Throwable> errors = new CopyOnWriteArrayList<Throwable>();
        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    for (FakeScheduler.Task task : snapshot) {
                        if (!task.cancelled) task.run();
                    }
                } catch (Throwable failure) {
                    errors.add(failure);
                }
            }
        }, "xrs-test-async-driver");
        long runStart = System.nanoTime();
        worker.start();
        worker.join(10000L);
        long runElapsed = (System.nanoTime() - runStart) / 1_000_000L;
        assertFalse(worker.isAlive(), "异步任务不得卡死");
        assertTrue(errors.isEmpty(), "异步任务异常: " + errors);
        assertTrue(probe.executes.get() > baseline, "异步路径必须真实执行 JDBC");
        assertTrue(runElapsed >= 100L, "慢库任务真实耗时至少 100ms，实际 " + runElapsed + "ms");
        assertFalse(probe.threads.isEmpty());
        for (String threadName : probe.threads) {
            assertTrue(threadName.startsWith("XrSearch-JDBC-"),
                    "JDBC 必须在专用执行器线程执行，实际线程: " + threadName);
        }
        assertTrue(scheduler.tasks().stream().anyMatch(t -> !t.async),
                "重置命令完成后必须回主线程回调");
        storage.close();
    }
}
