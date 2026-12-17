package com.xrsearch.gui;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.loot.LootTable;
import com.xrsearch.command.XrCommand;
import org.bukkit.command.CommandSender;
import java.nio.file.Files;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** P0-02：GUI 保存路径不在主线程写盘，任务异步执行且回调落盘结果。 */
class GuiFileIoAffinityTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void guiSaveIsQueuedAsyncAndDoesNotBlockServerThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        LootTable table = plugin.getLootManager().getTable("civilian");
        assertNotNull(table);
        table.setDisplayName("&a异步保存");
        final AtomicReference<Boolean> result = new AtomicReference<Boolean>();
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            assertFalse(plugin.getLootManager().save(table), "主线程同步保存必须被拒绝");
            FakeBukkit.scheduler().clear();
            long start = System.nanoTime();
            plugin.getLootManager().saveAsync(table, new java.util.function.Consumer<Boolean>() {
                @Override public void accept(Boolean ok) { result.set(ok); }
            });
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs < 50L, "GUI 保存不得阻塞事件线程，实际 " + elapsedMs + "ms");
            assertNotNull(FakeBukkit.scheduler().lastAsync(), "保存必须交给异步线程");
            assertNull(result.get(), "未执行异步任务前不应完成写盘");
        } finally {
            ServerThreads.restore(previous);
        }
        FakeBukkit.scheduler().lastAsync().run();
        assertEquals(Boolean.TRUE, result.get(), "异步保存成功必须回调 true");
        String content = new String(java.nio.file.Files.readAllBytes(dir.resolve("loot").resolve("civilian.yml")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(content.contains("异步保存"), "磁盘应包含新显示名");
    }

    private static CommandSender sender(final java.util.List<String> out) {
        return (CommandSender) java.lang.reflect.Proxy.newProxyInstance(
                GuiFileIoAffinityTest.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, new java.lang.reflect.InvocationHandler() {
                    @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
                        String name = method.getName();
                        if ("hasPermission".equals(name)) return Boolean.TRUE;
                        if ("getName".equals(name)) return "Admin";
                        if ("sendMessage".equals(name) && args != null && args.length > 0) {
                            out.add(String.valueOf(args[0]));
                            return null;
                        }
                        if ("sendMessage".equals(name) && args != null && args.length > 0 && args[0] instanceof String[]) {
                            for (String line : (String[]) args[0]) out.add(line);
                            return null;
                        }
                        if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(proxy));
                        if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
                        if ("toString".equals(name)) return "FakeCommandSender";
                        return null;
                    }
                });
    }

    @Test
    void backupRestoreCommandIsAsyncAndRestoresDiskThenReloads(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        Files.write(dir.resolve("config.yml"), "config-version: 2\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        String backup = com.xrsearch.util.BackupUtil.create(plugin);
        Files.write(dir.resolve("loot").resolve("civilian.yml"),
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        final java.util.List<String> messages = new java.util.ArrayList<String>();
        XrCommand command = new XrCommand(plugin);
        FakeScheduler scheduler = FakeBukkit.scheduler();
        scheduler.clear();
        long start = System.nanoTime();
        command.onCommand(sender(messages), null, "xrs", new String[]{"backup", "restore", backup});
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(elapsedMs < 50L, "备份恢复命令不得在命令线程做文件 IO，实际 " + elapsedMs + "ms");
        assertTrue(String.valueOf(Files.readAllLines(dir.resolve("loot").resolve("civilian.yml")))
                        .contains("IRON_INGOT"), "异步任务执行前不得发生同步恢复");
        FakeScheduler.Task async = scheduler.lastAsync();
        assertNotNull(async, "备份恢复必须交给异步线程");
        async.run();
        FakeScheduler.Task finish = scheduler.lastSync();
        assertNotNull(finish, "恢复完成后的重载/提示必须回主线程调度");
        finish.run();
        assertTrue(String.valueOf(Files.readAllLines(dir.resolve("loot").resolve("civilian.yml")))
                .contains("DIAMOND"), "异步恢复后磁盘内容应回到备份版本");
        assertTrue(messages.toString().contains("已经") || messages.toString().contains("恢复")
                        || !messages.isEmpty(), "应发送恢复完成结果");
    }

    @Test
    @SuppressWarnings("unchecked")
    void reloadCommandUsesAsyncEntryAndStaysUnder50msWithSlowAsyncTask(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        final XrSearchContext real = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        real.getMessages().load();
        real.getLootManager().loadAll();
        final java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<Boolean>> callbackRef =
                new java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<Boolean>>();
        final java.util.concurrent.atomic.AtomicInteger asyncCalls = new java.util.concurrent.atomic.AtomicInteger();
        final FakeScheduler scheduler = FakeBukkit.scheduler();
        scheduler.clear();
        XrSearchContext proxyPlugin = (XrSearchContext) java.lang.reflect.Proxy.newProxyInstance(
                GuiFileIoAffinityTest.class.getClassLoader(), new Class<?>[]{XrSearchContext.class},
                new java.lang.reflect.InvocationHandler() {
                    @Override public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) throws Throwable {
                        if ("reloadAllAsync".equals(method.getName())) {
                            asyncCalls.incrementAndGet();
                            callbackRef.set((java.util.function.Consumer<Boolean>) args[0]);
                            // 模拟阻塞文件系统：真正的文件工作只在异步任务中发生。
                            com.xrsearch.compat.Scheduler.runAsync(new Runnable() {
                                @Override public void run() {
                                    try { Thread.sleep(200L); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                                    final java.util.function.Consumer<Boolean> cb = callbackRef.get();
                                    com.xrsearch.compat.Scheduler.run(new Runnable() {
                                        @Override public void run() { if (cb != null) cb.accept(Boolean.TRUE); }
                                    });
                                }
                            });
                            return null;
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException wrapped) {
                            throw wrapped.getCause();
                        }
                    }
                });
        final java.util.List<String> messages = new java.util.ArrayList<String>();
        XrCommand command = new XrCommand(proxyPlugin);
        long start = System.nanoTime();
        Boolean handled = command.onCommand(sender(messages), null, "xrs", new String[]{"reload"});
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(elapsedMs < 50L, "/xrs reload 命令线程不得阻塞于文件 IO，实际 " + elapsedMs + "ms");
        assertEquals(Boolean.TRUE, handled);
        assertEquals(1, asyncCalls.get(), "必须调用异步重载入口");
        assertNotNull(scheduler.lastAsync(), "重载文件工作必须投递异步线程");
        scheduler.lastAsync().run();
        FakeScheduler.Task finish = scheduler.lastSync();
        assertNotNull(finish, "快照应用与回调必须回主线程");
        finish.run();
        assertFalse(messages.isEmpty(), "重载完成必须向命令发送者反馈");
    }
}
