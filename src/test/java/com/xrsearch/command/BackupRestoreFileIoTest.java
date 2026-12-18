package com.xrsearch.command;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.command.CommandSender;
import org.bukkit.Material;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/** P0-02：备份创建/恢复命令只入队异步任务，主线程 tick 不做阻塞文件 IO。 */
class BackupRestoreFileIoTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void backupCommandIsAsyncAndCreatesArchive(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        XrCommand command = new XrCommand(plugin);
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommandSender.class}, new InvocationHandler() {
                    @Override public Object invoke(Object p, Method m, Object[] a) {
                        if ("hasPermission".equals(m.getName())) return Boolean.TRUE;
                        if ("getName".equals(m.getName())) return "Admin";
                        if ("hashCode".equals(m.getName())) return Integer.valueOf(1);
                        if ("equals".equals(m.getName())) return Boolean.valueOf(p == a[0]);
                        return null;
                    }
                });
        FakeScheduler scheduler = FakeBukkit.scheduler();
        scheduler.clear();
        // 预热命令分发链路（类加载/反射/首调用），避免把冷启动开销误判成“命令线程做文件 IO”。
        // 与 ClaimJournalIoAffinityTest 的热路径预热同一做法，断言标准仍是 50ms。
        for (int warmUp = 0; warmUp < 3; warmUp++) {
            command.onCommand(sender, null, "xrs", new String[]{"version"});
        }
        long bestMs = Long.MAX_VALUE;
        for (int sample = 0; sample < 3; sample++) {
            long start = System.nanoTime();
            command.onCommand(sender, null, "xrs", new String[]{"backup", "create"});
            bestMs = Math.min(bestMs, (System.nanoTime() - start) / 1_000_000L);
        }
        long elapsedMs = bestMs;
        assertTrue(elapsedMs < 50L, "备份命令不得在命令线程做文件 IO，实际 " + elapsedMs + "ms（3 次最小）");
        FakeScheduler.Task async = scheduler.lastAsync();
        assertNotNull(async, "备份必须投递异步任务");
        assertFalse(Files.exists(dir.resolve("backups")), "异步任务执行前不应创建备份目录");
        async.run();
        assertTrue(Files.isDirectory(dir.resolve("backups")), "异步任务应生成备份目录");
        try (java.util.stream.Stream<Path> children = Files.list(dir.resolve("backups"))) {
            assertTrue(children.findAny().isPresent());
        }
    }
}
