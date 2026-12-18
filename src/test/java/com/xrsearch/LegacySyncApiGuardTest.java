package com.xrsearch;

import com.xrsearch.compat.ServerThreads;
import com.xrsearch.loot.LootTable;
import com.xrsearch.testsupport.FakeBukkit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-01：旧公共同步 API 在服务器主线程/区域线程不得执行文件 IO。 */
class LegacySyncApiGuardTest {

    @BeforeEach
    void boot() {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
    }

    @AfterEach
    void stop() {
        ServerThreads.restore(null);
        FakeBukkit.uninstall();
    }

    @Test
    void lootTableSaveRejectsServerThreadWithoutWriting(@TempDir Path dir) throws Exception {
        LootTable table = new LootTable("guard");
        Path out = dir.resolve("guard.yml");
        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        try {
            assertThrows(IllegalStateException.class, new org.junit.jupiter.api.function.Executable() {
                @Override
                public void execute() {
                    table.save(out.toFile());
                }
            }, "LootTable.save(File) 在服务器线程必须立即拒绝");
        } finally {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs < 50L, "拒绝必须快速返回，实际 " + elapsedMs + "ms");
        }
        assertFalse(Files.exists(out), "被拒绝的保存不得创建/写入文件");

        // 非服务器线程（测试/后台）仍保持兼容签名可用。
        table.save(out.toFile());
        assertTrue(Files.exists(out));
        assertTrue(new String(Files.readAllBytes(out), java.nio.charset.StandardCharsets.UTF_8)
                .contains("guard"));
    }

    @SuppressWarnings("unchecked")
    private static XrSearch allocatePlugin() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field field = unsafeClass.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        Object unsafe = field.get(null);
        java.lang.reflect.Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        return (XrSearch) allocate.invoke(unsafe, XrSearch.class);
    }

    @Test
    void xrSearchSyncReloadApisRejectServerThreadWithoutIo() throws Exception {
        XrSearch plugin = allocatePlugin();
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            long start = System.nanoTime();
            boolean checked = plugin.reloadAllChecked();
            plugin.reloadAll();
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertFalse(checked, "服务器线程调用 reloadAllChecked 必须失败关闭");
            assertTrue(elapsedMs < 100L, "服务器线程同步重载入口必须快速拒绝，实际 " + elapsedMs + "ms");
            assertEquals(0, FakeBukkit.scheduler().tasks().size(),
                    "未初始化插件在服务器线程调用同步入口应 fail-fast，不部署任何文件 IO 任务");
        } finally {
            ServerThreads.restore(previous);
        }
        // 对外异步入口存在且保留兼容签名。
        assertTrue(XrSearchContext.class.getMethod("reloadAllAsync", java.util.function.Consumer.class) != null);
    }
}
