package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** P0-07：points.yml 写失败时 awaitPending 必须失败，并生成完整应急文件。 */
class PointsShutdownFailureTest {
    @BeforeEach
    void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach
    void stop() { FakeBukkit.uninstall(); }

    @Test
    void writeFailureKeepsDirtyGeneratesEmergencyAndRecoversConsistently(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Closer", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 5, 64, 5, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        PointRepository repo = (PointRepository) TestFixtures.getField(SearchManager.class, manager, "points");
        repo.virtualPut("custom:1", "civilian");
        UUID uuid = player.getUniqueId();
        assertTrue(plugin.getStorage().setLastLoot(uuid, point.key(), 123456L));

        // 破坏目标：把 points.yml 变成目录，原子替换必然失败。
        Path pointsFile = dir.resolve("points.yml");
        Files.deleteIfExists(pointsFile);
        Files.createDirectory(pointsFile);
        FakeBukkit.scheduler().clear();
        manager.save();
        FakeScheduler scheduler = FakeBukkit.scheduler();
        for (int i = 0; i < 3; i++) {
            for (FakeScheduler.Task t : scheduler.tasks()) {
                if (t.async && t.runnable != null) t.run();
            }
            for (FakeScheduler.Task t : scheduler.tasks()) {
                if (!t.async && t.runnable != null && t.delay > 0) t.run();
            }
        }
        assertTrue(manager.hasUnsavedPoints(), "写失败后必须保留脏状态");
        assertFalse(manager.awaitPendingWrites(100L), "写失败时关服等待不得返回成功");
        java.io.File recovery = manager.dumpEmergencyPoints();
        assertNotNull(recovery, "必须写出应急点位文件");
        String content = new String(Files.readAllBytes(recovery.toPath()), StandardCharsets.UTF_8);
        assertTrue(content.contains(point.key()) || content.contains("civilian"), "应急文件必须包含点位: " + content);
        assertTrue(content.contains("custom:1"), "应急文件必须包含虚拟点映射: " + content);

        // 恢复磁盘后重新落盘，并验证新实例加载到的点、虚拟映射与冷却完全一致。
        Files.delete(pointsFile);
        assertTrue(manager.saveNow(), "恢复可写后 saveNow 应成功");
        assertFalse(manager.hasUnsavedPoints());
        plugin.getStorage().close();
        XrSearchContext reloaded = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reloaded.getLootManager().loadAll();
        reloaded.getSearchManager().load();
        assertNotNull(reloaded.getSearchManager().getPoint(block), "恢复后点位必须存在");
        assertEquals(1, reloaded.getSearchManager().virtualKeyCount(), "恢复后虚拟点映射数量一致");
        assertEquals(123456L, reloaded.getStorage().getLastLoot(uuid, point.key()), "恢复后冷却一致");
        reloaded.getStorage().close();
    }
}
