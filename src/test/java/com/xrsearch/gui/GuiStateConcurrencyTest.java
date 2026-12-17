package com.xrsearch.gui;

import com.xrsearch.XrSearchContext;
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

/** P1-04：重载替换表对象后旧编辑器引用被拒绝，不能覆盖新配置。 */
class GuiStateConcurrencyTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void staleTableReferenceCannotBeSavedAfterReload(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        LootTable old = plugin.getLootManager().getTable("civilian");
        assertNotNull(old);
        // 磁盘更新后 loadAll 一次性替换表对象。
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.GOLD_INGOT, 100));
        plugin.getLootManager().loadAll();
        LootTable fresh = plugin.getLootManager().getTable("civilian");
        assertNotNull(fresh);
        assertNotSame(old, fresh);
        assertTrue(plugin.getLootManager().isCurrent(fresh));
        assertFalse(plugin.getLootManager().isCurrent(old));
        final AtomicReference<Boolean> result = new AtomicReference<Boolean>();
        plugin.getLootManager().saveAsync(old, new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean ok) { result.set(ok); }
        });
        assertEquals(Boolean.FALSE, result.get(), "旧表保存必须同步拒绝并回调 false");
        assertNull(FakeBukkit.scheduler().lastAsync(), "不得为失效表调度写盘任务");
    }
}
