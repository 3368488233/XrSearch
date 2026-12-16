package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 并发回归：旧实现先 remove(session) 再 remove(pointLock)，中间窗口会让旧会话
 * 把同一玩家新会话刚抢到的点位锁删掉，导致同一容器出现双开会话。
 * 这里用双线程屏障反复触发 removeSession 与 startSearch 的交错，验证：
 * - 新会话创建成功时点位锁必然存在且归属新玩家；
 * - 新会话创建失败时不会残留孤儿锁；
 * - 清理完成后点位锁必然释放。
 */
class SearchManagerConcurrencyTest {

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void reset() {
        FakeBukkit.scheduler().clear();
        FakeBukkit.clearEvents();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, UUID> locksOf(SearchManager manager) throws Exception {
        Object registry = TestFixtures.getField(SearchManager.class, manager, "pointLocks");
        Field locks = registry.getClass().getDeclaredField("locks");
        locks.setAccessible(true);
        return (Map<String, UUID>) locks.get(registry);
    }

    private static SettingsSnapshot snapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.defaultSearchMillis = 100L;
                settings.slotProgressEnabled = false;
                settings.progressDisplay = "NONE";
                settings.cancelMoveDistance = 0.0D;
            }
        });
    }

    @Test
    void oldSessionCleanupCannotDropNewSessionPointLock(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player playerA = FakeBukkit.createPlayer("Alice", "world");
        Player playerB = FakeBukkit.createPlayer("Bob", "world");
        PlayerState stateA = FakeBukkit.state(playerA);
        PlayerState stateB = FakeBukkit.state(playerB);

        int iterations = 120;
        for (int i = 0; i < iterations; i++) {
            Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 100 + i, 64, 0, Material.CHEST);
            SearchPoint point = manager.link(block, "civilian", "");
            assertNotNull(point);
            assertTrue(manager.startSearch(playerA, point), "初始会话应创建成功 #" + i);
            final SearchSession oldSession = manager.getSession(playerA);
            assertNotNull(oldSession);

            final CountDownLatch ready = new CountDownLatch(2);
            final CountDownLatch go = new CountDownLatch(1);
            final AtomicBoolean newStarted = new AtomicBoolean(false);
            Thread cleanup = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        go.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    manager.removeSession(playerA, oldSession);
                }
            }, "xrs-cleanup-" + i);
            Thread starter = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        go.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                    newStarted.set(manager.startSearch(playerB, point));
                }
            }, "xrs-start-" + i);
            cleanup.start();
            starter.start();
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            go.countDown();
            cleanup.join(3000L);
            starter.join(3000L);
            assertFalse(cleanup.isAlive() || starter.isAlive(), "线程不应卡死");

            Map<String, UUID> locks = locksOf(manager);
            if (newStarted.get()) {
                assertTrue(manager.getSession(playerB) != null, "新会话应已登记 #" + i);
                assertEquals(playerB.getUniqueId(), locks.get(point.key()),
                        "新会话成功时点位锁必须归属 Bob（不能被旧会话清理误删）#" + i);
                manager.removeSession(playerB, manager.getSession(playerB));
            } else {
                assertNull(manager.getSession(playerB), "未创建成功时不应登记新会话 #" + i);
                assertNull(locks.get(point.key()), "创建失败时不应残留孤儿锁 #" + i);
            }
            assertFalse(manager.getSession(playerA) != null && manager.getSession(playerA) != oldSession
                    && stateA.openInventory == null && !newStarted.get(), "状态一致性");
            // 清掉可能残留的 A 会话
            manager.removeSession(playerA, oldSession);
            assertNull(locks.get(point.key()), "全部清理后点位锁必须释放 #" + i);
        }
    }

    @Test
    void samePlayerReopenDuringOldCleanupKeepsLock(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.IRON_INGOT, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Carol", "world");
        int iterations = 80;
        int startedCount = 0;
        for (int i = 0; i < iterations; i++) {
            Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 500 + i, 64, 0, Material.CHEST);
            SearchPoint point = manager.link(block, "civilian", "");
            assertNotNull(point);
            assertTrue(manager.startSearch(player, point));
            final SearchSession oldSession = manager.getSession(player);
            final CountDownLatch go = new CountDownLatch(1);
            final CountDownLatch ready = new CountDownLatch(2);
            final AtomicBoolean started = new AtomicBoolean(false);
            Thread cleanup = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    manager.removeSession(player, oldSession);
                }
            });
            Thread starter = new Thread(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try { go.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                    started.set(manager.startSearch(player, point));
                }
            });
            cleanup.start();
            starter.start();
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            go.countDown();
            cleanup.join(3000L);
            starter.join(3000L);
            Map<String, UUID> locks = locksOf(manager);
            SearchSession current = manager.getSession(player);
            if (started.get()) {
                startedCount++;
                assertNotNull(current);
                assertNotSame(oldSession, current);
                assertEquals(player.getUniqueId(), locks.get(point.key()),
                        "同一玩家重开成功时锁必须归属该玩家，旧清理不能误删 #" + i);
                manager.removeSession(player, current);
            } else {
                assertNull(current, "未创建成功时不应有会话 #" + i);
                assertNull(locks.get(point.key()), "未创建成功时不应有锁 #" + i);
            }
        }
        assertTrue(startedCount > 0, "至少应出现若干次重开成功，验证到真实交错");
    }
}
