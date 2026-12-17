package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** P0-05：Folia 空 runFor 句柄/退出清理 starting 与点位锁；同玩家可重开、其他玩家可用同一点位。 */
class FoliaStartCleanupTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    private static Object staticField(String name) throws Exception {
        Field field = Scheduler.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(null);
    }

    private static void setStaticField(String name, Object value) throws Exception {
        Field field = Scheduler.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void runAsyncTasksOnWorker(FakeScheduler scheduler) throws Exception {
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (task.async && !task.cancelled) {
                Thread worker = new Thread(task.runnable, "xrs-folia-async");
                worker.start();
                worker.join(5000L);
                assertFalse(worker.isAlive(), "异步任务不得卡死");
            }
        }
    }

    private static void pump(FakeScheduler scheduler) {
        for (int round = 0; round < 8; round++) {
            boolean ran = false;
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled && !task.async) {
                    task.run();
                    task.cancelled = true;
                    ran = true;
                }
                if (task.async && !task.cancelled) {
                    task.run();
                    task.cancelled = true;
                    ran = true;
                }
            }
            if (!ran) break;
        }
    }

    @Test
    void emptyFoliaRunForCleansStartingLockAndAllowsReopenAndOtherPlayer(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player playerA = FakeBukkit.createPlayer("FoliaA", "world");
        Player playerB = FakeBukkit.createPlayer("FoliaB", "world");
        FakeBukkit.state(playerA).deniedPermissions.add("xrsearch.bypass");
        FakeBukkit.state(playerB).deniedPermissions.add("xrsearch.bypass");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 44, 64, 44, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Object oldFolia = staticField("folia");
        Object oldResolved = staticField("entityResolved");
        try {
            assertTrue(manager.startSearch(playerA, point), "H2 异步占位路径应受理");
            SessionRegistry registry = (SessionRegistry) TestFixtures.getField(
                    SearchManager.class, manager, "sessions");
            assertTrue(registry.isStarting(playerA.getUniqueId()), "异步开始应登记 starting 租约");
            assertFalse(manager.startSearch(playerB, point), "A 仍占点位锁时 B 不能抢同一点位");

            // 模拟 Folia 玩家退出：PlayerQuit 必须立刻清 starting 并释放点位锁。
            FakeBukkit.state(playerA).online = false;
            manager.handlePlayerQuit(playerA);
            assertFalse(registry.isStarting(playerA.getUniqueId()), "退出后 starting 必须立即清理");
            FakeScheduler scheduler = FakeBukkit.scheduler();
            // 排队中的占位任务在 worker 线程完成时，迟到回调不得再创建会话或残留占位。
            runAsyncTasksOnWorker(scheduler);
            assertNull(manager.getSession(playerA), "退出玩家不得再创建会话");
            // 空闲锁必须立即可复用：同一玩家退出后重开、其他玩家使用同一点位都能受理。
            FakeBukkit.state(playerA).online = true;
            FakeBukkit.scheduler().clear();
            assertTrue(manager.startSearch(playerA, point), "同一玩家退出清理后可重新开始（锁未残留）");
            assertTrue(registry.isStarting(playerA.getUniqueId()));
            FakeBukkit.state(playerA).online = false;
            manager.handlePlayerQuit(playerA);
            FakeBukkit.scheduler().clear();
            assertTrue(manager.startSearch(playerB, point), "其他玩家应能使用已释放的同一点位");
            assertTrue(registry.isStarting(playerB.getUniqueId()));
        } finally {
            setStaticField("folia", oldFolia);
            setStaticField("entityResolved", oldResolved);
        }
        plugin.getStorage().close();
    }

    @Test
    void dispatchFailureDuringReservationCallbackReleasesLockForReopen(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPluginWithH2(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        final SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("FoliaC", "world");
        FakeBukkit.state(player).deniedPermissions.add("xrsearch.bypass");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 54, 64, 54, Material.CHEST);
        final SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Object oldFolia = staticField("folia");
        Object oldResolved = staticField("entityResolved");
        try {
            assertTrue(manager.startSearch(player, point));
            FakeScheduler.Task reserveTask = FakeBukkit.scheduler().lastAsync();
            assertNotNull(reserveTask);
            // 占位任务在 worker 线程执行；此时 Folia EntityScheduler 返回空句柄。
            setStaticField("folia", Boolean.TRUE);
            setStaticField("entityResolved", Boolean.FALSE);
            Thread worker = new Thread(reserveTask.runnable, "xrs-folia-reservation");
            worker.start();
            worker.join(5000L);
            assertFalse(worker.isAlive());
            SessionRegistry registry = (SessionRegistry) TestFixtures.getField(
                    SearchManager.class, manager, "sessions");
            assertFalse(registry.isStarting(player.getUniqueId()), "空 runFor 回调必须清理 starting");
            // 清理后同一点位可被其他玩家立即使用。
            setStaticField("folia", oldFolia);
            setStaticField("entityResolved", oldResolved);
            Player other = FakeBukkit.createPlayer("FoliaD", "world");
            FakeBukkit.state(other).deniedPermissions.add("xrsearch.bypass");
            assertTrue(manager.startSearch(other, point), "调度失败清理后其他玩家必须可用同一点位");
        } finally {
            setStaticField("folia", oldFolia);
            setStaticField("entityResolved", oldResolved);
        }
        plugin.getStorage().close();
    }
}
