package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/** P0-02：重载闸门与搜刮入口竞态——重载期间拒绝新会话，结束后可正常打开。 */
class CancelReloadRaceTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void startDuringReloadIsRejectedFastAndAfterReloadWorks(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 120));
        SettingsSnapshot snapshot = TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override public void customize(Settings s) { s.defaultSearchMillis = 120L; }
        });
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot);
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Racer", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 9, 64, 9, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        manager.beginReload();
        try {
            long start = System.nanoTime();
            assertFalse(manager.startSearch(player, point), "重载期间必须拒绝新搜刮");
            assertTrue((System.nanoTime() - start) / 1_000_000L < 50L, "拒绝必须在主线程快速返回");
            assertEquals(0, manager.activeSessions());
        } finally {
            manager.endReload();
        }
        assertTrue(manager.startSearch(player, point), "重载结束后应允许正常开始");
        manager.handlePlayerQuit(player);
        assertEquals(0, manager.activeSessions());
        plugin.getStorage().close();
    }
}
