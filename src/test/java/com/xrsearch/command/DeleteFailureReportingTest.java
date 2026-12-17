package com.xrsearch.command;

import com.xrsearch.XrSearchContext;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.storage.Storage;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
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
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/** P1-05：删除失败不得发送成功文本、内存与数据库一致，重试成功后清理完成。 */
class DeleteFailureReportingTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    private static void pump(FakeScheduler scheduler) {
        for (int round = 0; round < 12; round++) {
            boolean ran = false;
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled) {
                    task.run();
                    task.cancelled = true;
                    ran = true;
                }
            }
            if (!ran) break;
        }
    }

    @Test
    void failedResetDoesNotReportSuccessAndRetryCompletes(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        final SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Deleter", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 61, 64, 61, Material.CHEST);
        final SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        point.setGlobalResetAt(123456L);
        final Storage real = plugin.getStorage();
        final String key = point.key();
        assertTrue(real.setLastLoot(player.getUniqueId(), key, 555L));

        final AtomicBoolean failNextDelete = new AtomicBoolean(true);
        Storage wrapper = (Storage) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Storage.class}, new InvocationHandler() {
                    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if ("removePointsChecked".equals(method.getName()) && failNextDelete.getAndSet(false)) {
                            return Storage.DeleteResult.failed(0);
                        }
                        if ("removeChecked".equals(method.getName()) && failNextDelete.get()) {
                            return Storage.DeleteResult.failed(0);
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    }
                });
        TestFixtures.setField(plugin.getClass(), plugin, "storage", wrapper);
        java.lang.reflect.Field storageField = null;
        for (Class<?> type = manager.getClass(); type != null; type = type.getSuperclass()) {
            try { storageField = type.getDeclaredField("storage"); break; }
            catch (NoSuchFieldException ignored) { }
        }
        assertNotNull(storageField, "SearchManager storage 字段必须存在");
        storageField.setAccessible(true);
        storageField.set(manager, wrapper);

        final List<String> messages = new CopyOnWriteArrayList<String>();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommandSender.class}, new InvocationHandler() {
                    @Override public Object invoke(Object p, Method m, Object[] a) {
                        if ("hasPermission".equals(m.getName())) return Boolean.TRUE;
                        if ("getName".equals(m.getName())) return "Admin";
                        if ("sendMessage".equals(m.getName()) && a != null && a.length > 0) {
                            messages.add(String.valueOf(a[0]));
                            return null;
                        }
                        if ("hashCode".equals(m.getName())) return Integer.valueOf(2);
                        if ("equals".equals(m.getName())) return Boolean.valueOf(p == a[0]);
                        return null;
                    }
                });
        XrCommand command = new XrCommand(plugin);
        FakeScheduler scheduler = FakeBukkit.scheduler();
        scheduler.clear();
        command.onCommand(sender, null, "xrs", new String[]{"reset", "civilian"});
        pump(scheduler);
        assertFalse(messages.contains("已重置") && messages.stream().anyMatch(s -> s.contains("已重置")),
                "删除失败不得发送成功文本，实际: " + messages);
        assertTrue(messages.stream().anyMatch(s -> s.contains("冷却删除失败")),
                "失败必须显式回报错误，实际: " + messages);
        assertEquals(123456L, point.getGlobalResetAt(), "删除失败必须恢复全服冷却快照");
        assertEquals(555L, real.getLastLoot(player.getUniqueId(), key), "数据库记录不得被伪成功删除");

        // 重试：存储恢复后必须真正删除并只在此时发送成功文本。
        messages.clear();
        scheduler.clear();
        command.onCommand(sender, null, "xrs", new String[]{"reset", "civilian"});
        pump(scheduler);
        assertTrue(messages.stream().anyMatch(s -> s.contains("已重置")),
                "重试成功必须发送成功文本，实际: " + messages);
        assertEquals(0L, real.getLastLoot(player.getUniqueId(), key), "重试后数据库冷却必须清空");
        assertEquals(0L, point.getGlobalResetAt(), "重试后内存全服冷却必须清空");
        real.close();
    }
}
