package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** P1-01：32 半径压力下 auto 分片执行，单个 tick 预算受控且完成数量正确。 */
class AutoLinkBudgetTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void autoLinkSlicesAcrossTicksAndCompletes(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Builder", "world");
        World world = FakeBukkit.world("world");
        int placed = 0;
        // 间隔 2 格放置，避免双箱邻接判定把相邻箱子视作已绑定。
        for (int x = -4; x <= 4; x += 2) {
            for (int z = -4; z <= 4; z += 2) {
                FakeBukkit.worlds().block(world, x, 64, z, Material.CHEST);
                placed++;
            }
        }
        Block center = world.getBlockAt(0, 64, 0);
        final AtomicReference<Integer> result = new AtomicReference<Integer>();
        manager.autoLinkAsync(player, center, 4, "civilian", new java.util.function.Consumer<Integer>() {
            @Override public void accept(Integer count) { result.set(count); }
        });
        FakeScheduler scheduler = FakeBukkit.scheduler();
        Set<Integer> executed = new HashSet<Integer>();
        long firstSliceMs = -1L;
        for (int guard = 0; guard < 500 && result.get() == null; guard++) {
            FakeScheduler.Task next = null;
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled && executed.add(task.id)) {
                    next = task;
                    break;
                }
            }
            if (next == null) {
                break;
            }
            long start = System.nanoTime();
            next.run();
            if (firstSliceMs < 0 && !next.async) {
                firstSliceMs = (System.nanoTime() - start) / 1_000_000L;
            }
        }
        assertNotNull(result.get(), "分片扫描必须最终完成并回调");
        assertEquals(Integer.valueOf(placed), result.get(), "应绑定全部 81 个箱子");
        assertTrue(firstSliceMs < 50L, "单 tick 分片必须 <= 50ms，实际 " + firstSliceMs + "ms");
    }

    @Test
    void radius32PressureSlicesStayWithinTickBudgetAndMatchSyncScan(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Radius32", "world");
        World world = FakeBukkit.world("world");
        int placed = 0;
        // 真正 32 半径压力：在 65x65x65 范围内分散放置容器，扫描预算/分片与全量同步扫描对照。
        for (int x = -32; x <= 32; x += 8) {
            for (int z = -32; z <= 32; z += 8) {
                FakeBukkit.worlds().block(world, x, 64, z, Material.CHEST);
                placed++;
            }
        }
        Block center = world.getBlockAt(0, 64, 0);
        final AtomicReference<Integer> result = new AtomicReference<Integer>();
        manager.autoLinkAsync(player, center, 32, "civilian", new java.util.function.Consumer<Integer>() {
            @Override public void accept(Integer count) { result.set(count); }
        });
        FakeScheduler scheduler = FakeBukkit.scheduler();
        Set<Integer> executed = new HashSet<Integer>();
        long maxSliceMs = 0L;
        for (int guard = 0; guard < 5000 && result.get() == null; guard++) {
            FakeScheduler.Task next = null;
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled && executed.add(task.id)) {
                    next = task;
                    break;
                }
            }
            if (next == null) {
                // 分片结束时会调度异步清理 + 主线程回调，重新扫描新任务。
                boolean progressed = false;
                for (FakeScheduler.Task task : scheduler.tasks()) {
                    if (!task.cancelled && executed.add(task.id)) {
                        next = task;
                        progressed = true;
                        break;
                    }
                }
                if (!progressed) break;
            }
            long start = System.nanoTime();
            next.run();
            if (!next.async) {
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                if (elapsedMs > maxSliceMs) maxSliceMs = elapsedMs;
            }
        }
        assertNotNull(result.get(), "32 半径分片扫描必须完成");
        assertTrue(result.get().intValue() > 0, "压力场景应绑定到容器，实际 " + result.get());
        assertTrue(maxSliceMs <= 50L, "32 半径压力下任一 tick 分片必须 <= 50ms，实测 " + maxSliceMs + "ms");

        // 用独立插件执行同步全量扫描，累计点位数必须与分片一致。
        java.nio.file.Path syncDir = dir.resolve("sync-copy");
        TestFixtures.writeLootTable(syncDir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext syncPlugin = TestFixtures.createPlugin(syncDir, TestFixtures.snapshot());
        syncPlugin.getLootManager().loadAll();
        int fullScanCount = syncPlugin.getSearchManager().autoLink(center, 32, "civilian");
        assertEquals(fullScanCount, result.get().intValue(), "分片累计点位数必须与全量扫描一致");
        assertTrue(placed >= 81);
    }

    @Test
    void cancelRollsBackAndDoesNotWritePointsFile(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        final SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Canceller", "world");
        World world = FakeBukkit.world("world");
        for (int x = -32; x <= 32; x += 8) {
            for (int z = -32; z <= 32; z += 8) {
                FakeBukkit.worlds().block(world, x, 64, z, Material.CHEST);
            }
        }
        final AtomicReference<Integer> done = new AtomicReference<Integer>();
        manager.autoLinkAsync(player, world.getBlockAt(0, 64, 0), 32, "civilian",
                new java.util.function.Consumer<Integer>() {
                    @Override public void accept(Integer count) { done.set(count); }
                });
        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task firstSlice = scheduler.lastSync();
        assertNotNull(firstSlice);
        firstSlice.run();
        manager.cancelAutoLink(player.getUniqueId());
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (!task.cancelled && task.id != firstSlice.id) task.run();
        }
        assertEquals(Integer.valueOf(0), done.get(), "取消后回调必须返回 0");
        assertEquals(0, manager.size(), "取消必须回滚已加入内存的点位");
        assertFalse(java.nio.file.Files.exists(dir.resolve("points.yml")), "取消后不得写盘 points.yml");
    }
}
