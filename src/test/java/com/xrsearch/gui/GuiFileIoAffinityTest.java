package com.xrsearch.gui;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.loot.LootTable;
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
}
