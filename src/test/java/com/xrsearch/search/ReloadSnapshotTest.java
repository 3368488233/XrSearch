package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.loot.LootManager;
import com.xrsearch.loot.LootTable;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

/** P0-02：重载分两段（异步 stageLoad + 主线程一次性 apply），应用前内存保持旧快照。 */
class ReloadSnapshotTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void stagedLootAndPointsOnlyReplaceOnApply(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        LootManager loot = plugin.getLootManager();
        loot.loadAll();
        SearchManager manager = plugin.getSearchManager();
        SearchPoint point = manager.link(
                FakeBukkit.worlds().block(FakeBukkit.world("world"), 41, 64, 41, Material.CHEST),
                "civilian", "");
        assertNotNull(point);
        manager.save();
        LootTable oldTable = loot.getTable("civilian");
        assertNotNull(oldTable);
        assertEquals(Material.DIAMOND.name(), oldTable.getEntries().get(0).getItem().getType().name());

        // 修改磁盘：新表改为金锭并加入一个新点位；stage 阶段不得修改运行期内存。
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.GOLD_INGOT, 100));
        SearchPoint diskPoint = new SearchPoint("world", 51, 64, 51, "civilian");
        java.util.Map<String, SearchPoint> diskPoints = new java.util.LinkedHashMap<String, SearchPoint>();
        diskPoints.put(diskPoint.key(), diskPoint);
        java.io.File pointsFile = dir.resolve("points.yml").toFile();
        org.bukkit.configuration.file.YamlConfiguration pointsYaml = new org.bukkit.configuration.file.YamlConfiguration();
        java.util.List<java.util.Map<String, Object>> list = new java.util.ArrayList<java.util.Map<String, Object>>();
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<String, Object>();
        row.put("world", "world"); row.put("x", Integer.valueOf(51)); row.put("y", Integer.valueOf(64));
        row.put("z", Integer.valueOf(51)); row.put("table", "civilian");
        list.add(row);
        pointsYaml.set("points", list);
        org.bukkit.configuration.file.YamlConfiguration center = new org.bukkit.configuration.file.YamlConfiguration();
        center.save(pointsFile);
        java.nio.file.Files.write(pointsFile.toPath(),
                pointsYaml.saveToString().getBytes(java.nio.charset.StandardCharsets.UTF_8));

        LootManager.StagedLoad lootStage = loot.stageLoad();
        SearchPersistence.LoadStage pointsStage = manager.stageLoad();
        assertSame(oldTable, loot.getTable("civilian"), "stage 阶段不得替换运行期表");
        assertEquals(Material.DIAMOND.name(), loot.getTable("civilian").getEntries().get(0).getItem().getType().name());
        assertNull(manager.getPoint(diskPoint.key()), "stage 阶段不得替换运行期点位");

        loot.applyStagedLoad(lootStage);
        manager.applyStagedLoad(pointsStage);
        LootTable newTable = loot.getTable("civilian");
        assertNotNull(newTable);
        assertNotSame(oldTable, newTable);
        assertEquals(Material.GOLD_INGOT.name(), newTable.getEntries().get(0).getItem().getType().name());
        assertNotNull(manager.getPoint(diskPoint.key()), "apply 后应一次性看到新点位");
        assertEquals(1, manager.size());
    }
}
