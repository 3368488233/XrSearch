package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.search.SearchSession;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-01：ClaimJournal 所有读/追加/压缩/force/move 只能发生在专用单线程执行器；
 * 开箱/首次揭示/完成/取消在主线程/区域线程不得阻塞，也不得直接操作文件。
 */
class ClaimJournalIoAffinityTest {

    private static final String IO_PREFIX = "XrSearch-ClaimJournal-IO";

    @BeforeAll
    static void warmUpHotPath() throws Exception {
        FakeBukkit.install();
        Path dir = java.nio.file.Files.createTempDirectory("xrs-affinity-warmup");
        XrSearchContext plugin = null;
        try {
            TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
            plugin = TestFixtures.createPlugin(dir, fastSnapshot());
            final XrSearchContext ctx = plugin;
            plugin.getLootManager().loadAll();
            SearchManager manager = plugin.getSearchManager();
            Player player = FakeBukkit.createPlayer("AffinityWarmup", "world");
            Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 90, 64, 90, Material.CHEST);
            SearchPoint point = manager.link(block, "civilian", "");
            assertNotNull(point);
            FakeBukkit.scheduler().clear();
            Boolean previous = ServerThreads.markServerThread(true);
            try {
                assertTrue(manager.startSearch(player, point));
            } finally {
                ServerThreads.restore(previous);
            }
            Driver warm = new Driver();
            warm.enforceTiming = false;
            warm.driveUntil(new Condition() {
                @Override
                public boolean ok() {
                    return manager.getSession(player) != null;
                }
            }, 40);
            Thread.sleep(130L);
            FakeScheduler.Task timer = warm.sessionTimer();
            assertNotNull(timer);
            previous = ServerThreads.markServerThread(true);
            try {
                timer.run();
            } finally {
                ServerThreads.restore(previous);
            }
            warm.driveUntil(new Condition() {
                @Override
                public boolean ok() {
                    return hasMaterial(FakeBukkit.state(player), Material.DIAMOND);
                }
            }, 40);
            SearchSession session = manager.getSession(player);
            assertNotNull(session);
            previous = ServerThreads.markServerThread(true);
            try {
                session.cancel("search.warmup");
            } finally {
                ServerThreads.restore(previous);
            }
            warm.driveUntil(new Condition() {
                @Override
                public boolean ok() {
                    return ctx.getStorage().pendingClaims().isEmpty();
                }
            }, 40);
        } finally {
            if (plugin != null) {
                plugin.getStorage().close();
            }
            ServerThreads.restore(null);
            FakeBukkit.uninstall();
        }
    }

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

    /** 测试用 IO 注入钩子：记录每次文件操作所在线程，可注入延迟与指定状态写失败。 */
    static final class IoHook implements Consumer<String> {
        final List<String> operations = Collections.synchronizedList(new ArrayList<String>());
        final Set<String> operationThreads = Collections.synchronizedSet(new HashSet<String>());
        volatile long delayMillis;
        volatile String failContaining;
        volatile boolean installed;

        @Override
        public void accept(String operation) {
            String threadName = Thread.currentThread().getName();
            operations.add(operation + "@" + threadName);
            operationThreads.add(threadName);
            if (delayMillis > 0L) {
                try {
                    Thread.sleep(delayMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            String fail = failContaining;
            if (fail != null && operation != null && operation.contains(fail)) {
                throw new IllegalStateException("injected IO failure: " + operation);
            }
        }

        boolean allOnJournalIoThread() {
            for (String threadName : operationThreads) {
                if (!threadName.startsWith(IO_PREFIX)) {
                    return false;
                }
            }
            return true;
        }

        boolean saw(String prefix) {
            synchronized (operations) {
                for (String op : operations) {
                    if (op.startsWith(prefix)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static void closeQuietly(ClaimJournal journal) {
        if (journal == null) {
            return;
        }
        try {
            Method close = ClaimJournal.class.getMethod("close");
            close.invoke(journal);
        } catch (Throwable ignored) {
            // 基线版本没有专用执行器与 close，忽略以让行为断言真实失败。
        }
    }

    private static ClaimJournal replaceJournal(Storage storage, Path dataDir, IoHook hook) throws Exception {
        Field field = YamlStorage.class.getDeclaredField("claimJournal");
        field.setAccessible(true);
        ClaimJournal old = (ClaimJournal) field.get(storage);
        closeQuietly(old);
        File file = dataDir.resolve("claims.journal").toFile();
        try {
            Constructor<ClaimJournal> ctor = ClaimJournal.class.getDeclaredConstructor(
                    File.class, java.util.logging.Logger.class, Consumer.class);
            ctor.setAccessible(true);
            ClaimJournal journal = ctor.newInstance(file, null, hook);
            hook.installed = true;
            field.set(storage, journal);
            return journal;
        } catch (NoSuchMethodException missingHook) {
            // 基线版本没有专用执行器/测试注入钩子：保留默认构造器，后续行为断言会真实失败。
            ClaimJournal journal = new ClaimJournal(file, null);
            field.set(storage, journal);
            return journal;
        }
    }

    private static SettingsSnapshot fastSnapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.progressDisplay = "XP";
                settings.slotProgressEnabled = true;
                settings.cancelMoveDistance = 0.0D;
                settings.autoCollect = false;
                settings.closeAction = "AUTO";
                settings.defaultSearchMillis = 100L;
                settings.qualitySpeeds.put("COMMON", 1.0D);
            }
        });
    }

    private static final class Driver {
        boolean enforceTiming = true;
        final FakeScheduler scheduler = FakeBukkit.scheduler();
        final Set<Integer> asyncRan = new HashSet<Integer>();
        final Set<Integer> syncRan = new HashSet<Integer>();

        void driveUntil(Condition condition, int maxRounds) throws Exception {
            for (int round = 0; round < maxRounds; round++) {
                boolean did = false;
                for (FakeScheduler.Task task : scheduler.tasks()) {
                    if (task.async && !task.cancelled && !asyncRan.contains(Integer.valueOf(task.id))) {
                        asyncRan.add(Integer.valueOf(task.id));
                        did = true;
                        final Throwable[] failure = new Throwable[1];
                        Thread worker = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    task.runnable.run();
                                } catch (Throwable t) {
                                    failure[0] = t;
                                }
                            }
                        }, "xrs-affinity-async");
                        worker.start();
                        worker.join(10000L);
                        assertFalse(worker.isAlive(), "异步任务不得卡死");
                        if (failure[0] != null) {
                            throw new AssertionError("异步行执行异常", failure[0]);
                        }
                    }
                }
                for (FakeScheduler.Task task : scheduler.tasks()) {
                    if (!task.async && task.period <= 0L && task.delay <= 0L && !task.cancelled
                            && !syncRan.contains(Integer.valueOf(task.id))) {
                        syncRan.add(Integer.valueOf(task.id));
                        did = true;
                        if (enforceTiming) {
                            assertServerTaskQuick(task);
                        } else {
                            task.run();
                        }
                    }
                }
                if (condition.ok()) {
                    return;
                }
                if (!did) {
                    break;
                }
            }
            assertTrue(condition.ok(), "异步 WAL fence 未在限定轮次内完成");
        }

        FakeScheduler.Task sessionTimer() {
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.async && task.period > 0L && !task.cancelled) {
                    return task;
                }
            }
            return null;
        }
    }

    private interface Condition {
        boolean ok() throws Exception;
    }

    private static void assertServerTaskQuick(FakeScheduler.Task task) {
        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        try {
            task.run();
        } finally {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs <= 50L, "区域线程任务不得阻塞，实际 " + elapsedMs + "ms");
        }
    }

    private static boolean hasMaterial(PlayerState state, Material material) {
        if (state.openInventory == null) {
            return false;
        }
        for (int i = 0; i < state.openInventory.getSize(); i++) {
            ItemStack item = state.openInventory.getItem(i);
            if (item != null && item.getType() == material) {
                return true;
            }
        }
        return false;
    }

    @Test
    void fullSessionFlowNeverTouchesJournalOnServerThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed, "ClaimJournal 必须提供专用单线程执行器/IO 注入入口");

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Affinity", "world");
        PlayerState state = FakeBukkit.state(player);
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 71, 64, 71, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        // 1) 开箱：主线程快速返回，WAL fence 未完成前不得显示界面。
        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        boolean accepted;
        try {
            accepted = manager.startSearch(player, point);
        } finally {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs <= 50L, "开箱入口不得等待 ClaimJournal，实际 " + elapsedMs + "ms");
        }
        assertTrue(accepted, "开箱请求应被受理并异步等待 WAL");
        assertNull(manager.getSession(player), "BEGIN/PAID 未落盘前不得创建/显示会话");
        assertTrue(hook.allOnJournalIoThread() || hook.operationThreads.isEmpty(),
                "文件操作线程异常: " + hook.operationThreads);

        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return manager.getSession(player) != null && state.openInventory != null;
            }
        }, 40);
        SearchSession session = manager.getSession(player);
        assertNotNull(session);
        assertTrue(hook.saw("append:PAID"), "落盘必须包含 PAID");
        assertTrue(hook.saw("append:BEGIN"), "落盘必须包含 BEGIN");
        assertTrue(hook.allOnJournalIoThread(), "所有 ClaimJournal IO 必须在专用线程: " + hook.operations);
        assertEquals(1, plugin.getStorage().pendingClaims().size());
        assertEquals(ClaimJournal.State.PAID, plugin.getStorage().pendingClaims().get(0).state);

        // 2) 首次揭示：区域线程 tick 只触发异步 AWARDED，不阻塞 tick；落盘前物品保持隐藏。
        Thread.sleep(130L);
        FakeScheduler.Task timer = driver.sessionTimer();
        assertNotNull(timer, "应存在会话 tick 任务");
        assertServerTaskQuick(timer);
        assertFalse(hasMaterial(state, Material.DIAMOND), "AWARDED 未落盘前奖励必须保持隐藏");
        assertEquals(ClaimJournal.State.PAID, plugin.getStorage().pendingClaims().get(0).state);
        assertTrue(hook.allOnJournalIoThread());

        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hasMaterial(state, Material.DIAMOND);
            }
        }, 20);
        assertTrue(hasMaterial(state, Material.DIAMOND), "AWARDED 成功后奖励应显示");
        assertEquals(ClaimJournal.State.AWARDED, plugin.getStorage().pendingClaims().get(0).state);
        assertTrue(hook.allOnJournalIoThread());

        // 3) 取消/完成：区域线程无 ClaimJournal 文件操作且快速返回，WAL 最终提交。
        previous = ServerThreads.markServerThread(true);
        long cancelStart = System.nanoTime();
        try {
            session.cancel("search.cancelled");
        } finally {
            long elapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs < 50L, "取消入口不得等待 ClaimJournal，实际 " + elapsedMs + "ms");
        }
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return plugin.getStorage().pendingClaims().isEmpty();
            }
        }, 40);
        assertTrue(plugin.getStorage().pendingClaims().isEmpty(), "完成后 WAL 应 COMMITTED/ROLLED_BACK");
        assertTrue(hook.allOnJournalIoThread(), "文件操作必须在专用单线程执行器: " + hook.operations);
        for (String op : hook.operations) {
            assertFalse(op.contains("@Server") || op.contains("@Region") || op.contains("@main"),
                    "服务器线程不得执行 ClaimJournal 文件操作: " + op);
        }
        plugin.getStorage().close();
    }

    @Test
    void awardedWriteFailureKeepsRewardHiddenAndRecovers(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        hook.failContaining = "AWARDED";
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed, "ClaimJournal 必须提供 IO 注入入口");

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("FailHidden", "world");
        PlayerState state = FakeBukkit.state(player);
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 72, 64, 72, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Boolean previous = ServerThreads.markServerThread(true);
        try {
            assertTrue(manager.startSearch(player, point));
        } finally {
            ServerThreads.restore(previous);
        }
        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return manager.getSession(player) != null && FakeBukkit.state(player).openInventory != null
                        || plugin.getStorage().pendingClaims().isEmpty();
            }
        }, 30);
        // 重新取玩家状态，避免匿名类 capture 旧引用问题（FakeBukkit state 不变）。
        Thread.sleep(130L);
        FakeScheduler.Task timer = driver.sessionTimer();
        assertNotNull(timer);
        assertServerTaskQuick(timer);
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return !plugin.getStorage().pendingClaims().isEmpty()
                        && plugin.getStorage().pendingClaims().get(0).state == ClaimJournal.State.PAID
                        && manager.getSession(player) == null;
            }
        }, 20);

        assertFalse(hasMaterial(FakeBukkit.state(player), Material.DIAMOND),
                "AWARDED 写失败时不得显示奖励");
        assertNull(manager.getSession(player), "失败会话必须收尾释放锁");
        List<ClaimJournal.ClaimRecord> pending = plugin.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "PAID 未决记录必须保留给恢复");
        assertEquals(ClaimJournal.State.PAID, pending.get(0).state);
        assertFalse(hook.operationThreads.isEmpty());
        assertTrue(hook.allOnJournalIoThread(), "文件操作线程异常: " + hook.operationThreads);

        // 恢复：成本 0 的记录可以安全回滚；奖励未显示、无冷却。
        assertEquals(1, manager.recoverPendingClaims());
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        plugin.getStorage().close();
    }

    @Test
    void normalCompletionNeverTouchesJournalOnServerThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed, "需要 IO 注入入口");

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("NormalFinish", "world");
        PlayerState state = FakeBukkit.state(player);
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 73, 64, 73, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        boolean accepted;
        try {
            accepted = manager.startSearch(player, point);
        } finally {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs <= 50L, "开箱入口不得等待 ClaimJournal，实际 " + elapsedMs + "ms");
        }
        assertTrue(accepted);

        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return manager.getSession(player) != null && state.openInventory != null;
            }
        }, 40);
        SearchSession session = manager.getSession(player);
        assertNotNull(session);

        Thread.sleep(130L);
        FakeScheduler.Task timer = driver.sessionTimer();
        assertNotNull(timer);
        assertServerTaskQuick(timer);
        assertFalse(hasMaterial(state, Material.DIAMOND), "AWARDED 未落盘前奖励必须保持隐藏");
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hasMaterial(state, Material.DIAMOND);
            }
        }, 20);
        assertTrue(hasMaterial(state, Material.DIAMOND));

        // 正常完成路径：再次 tick 进入 finishSearch；WAL COMMITTED 与冷却落盘全部异步，
        // 区域线程无 ClaimJournal 文件操作且单 tick <= 50ms。
        Thread.sleep(130L);
        assertServerTaskQuick(timer);
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hook.saw("append:COMMITTED") && plugin.getStorage().pendingClaims().isEmpty();
            }
        }, 40);
        assertTrue(hook.saw("append:COMMITTED"), "正常完成必须异步提交 COMMITTED");
        assertTrue(plugin.getStorage().pendingClaims().isEmpty(), "完成后 WAL 应 COMMITTED");
        assertNoForbiddenJournalThreads(hook);
        plugin.getStorage().close();
    }

    @Test
    void beginWriteFailureUnderDelayNeverTouchesJournalOnServerThread(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        hook.failContaining = "append:BEGIN";
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed);

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("BeginFail", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 74, 64, 74, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        boolean accepted;
        try {
            accepted = manager.startSearch(player, point);
        } finally {
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            ServerThreads.restore(previous);
            assertTrue(elapsedMs <= 50L, "BEGIN 写失败开箱入口不得阻塞，实际 " + elapsedMs + "ms");
        }
        assertTrue(accepted, "异步开箱应先受理，再由 WAL fence 失败关闭");
        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hook.saw("append:BEGIN") && manager.getSession(player) == null;
            }
        }, 20);
        assertTrue(hook.saw("append:BEGIN"));
        assertNull(manager.getSession(player), "BEGIN 写失败不得打开界面");
        assertNull(FakeBukkit.state(player).openInventory, "BEGIN 写失败不得显示界面");
        assertNoForbiddenJournalThreads(hook);
        plugin.getStorage().close();
    }

    @Test
    void commitWriteFailureOnNormalCompletionKeepsPendingAndServerThreadFree(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        hook.failContaining = "append:COMMITTED";
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed);

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("CommitFail", "world");
        PlayerState state = FakeBukkit.state(player);
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 75, 64, 75, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Boolean previous = ServerThreads.markServerThread(true);
        try {
            assertTrue(manager.startSearch(player, point));
        } finally {
            ServerThreads.restore(previous);
        }
        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return manager.getSession(player) != null && state.openInventory != null;
            }
        }, 40);
        SearchSession session = manager.getSession(player);
        assertNotNull(session);
        Thread.sleep(130L);
        FakeScheduler.Task timer = driver.sessionTimer();
        assertNotNull(timer);
        assertServerTaskQuick(timer);
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hasMaterial(state, Material.DIAMOND);
            }
        }, 20);
        assertTrue(hasMaterial(state, Material.DIAMOND));

        Thread.sleep(130L);
        assertServerTaskQuick(timer);
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hook.saw("append:COMMITTED");
            }
        }, 40);
        assertTrue(hook.saw("append:COMMITTED"));
        List<ClaimJournal.ClaimRecord> pending = plugin.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "COMMITTED 写失败必须保留 AWARDED 未决记录供恢复");
        assertEquals(ClaimJournal.State.AWARDED, pending.get(0).state);
        assertNoForbiddenJournalThreads(hook);
        plugin.getStorage().close();
    }

    @Test
    void rollbackWriteFailureOnCancelKeepsPendingAndServerThreadFree(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        IoHook hook = new IoHook();
        hook.delayMillis = 1000L;
        hook.failContaining = "append:ROLLED_BACK";
        replaceJournal(plugin.getStorage(), dir, hook);
        assertTrue(hook.installed);

        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("RollbackFail", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 76, 64, 76, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        Boolean previous = ServerThreads.markServerThread(true);
        try {
            assertTrue(manager.startSearch(player, point));
        } finally {
            ServerThreads.restore(previous);
        }
        Driver driver = new Driver();
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return manager.getSession(player) != null;
            }
        }, 40);
        SearchSession session = manager.getSession(player);
        assertNotNull(session);

        Boolean wasServer = ServerThreads.markServerThread(true);
        long cancelStart = System.nanoTime();
        try {
            session.cancel("search.cancelled");
        } finally {
            long elapsedMs = (System.nanoTime() - cancelStart) / 1_000_000L;
            ServerThreads.restore(wasServer);
            // 注意 restore(wasServer) 会恢复为 true 标记，再显式恢复外层。
            ServerThreads.restore(previous);
            assertTrue(elapsedMs <= 50L, "取消入口不得阻塞，实际 " + elapsedMs + "ms");
        }
        driver.driveUntil(new Condition() {
            @Override
            public boolean ok() {
                return hook.saw("append:ROLLED_BACK");
            }
        }, 40);
        assertTrue(hook.saw("append:ROLLED_BACK"));
        List<ClaimJournal.ClaimRecord> pending = plugin.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "ROLLED_BACK 写失败必须保留未决记录供恢复");
        assertNoForbiddenJournalThreads(hook);
        plugin.getStorage().close();
    }

    private static void assertNoForbiddenJournalThreads(IoHook hook) {
        assertTrue(hook.allOnJournalIoThread(), "文件操作必须在专用单线程执行器: " + hook.operations);
        for (String op : hook.operations) {
            assertFalse(op.contains("@Server") || op.contains("@Region") || op.contains("@main"),
                    "服务器线程不得执行 ClaimJournal 文件操作: " + op);
        }
    }

    @Test
    void directSyncJournalCallsRejectServerThreadQuickly(@TempDir Path dir) throws Exception {
        ClaimJournal journal = new ClaimJournal(dir.resolve("claims.journal").toFile(), null);
        Boolean previous = ServerThreads.markServerThread(true);
        long start = System.nanoTime();
        try {
            assertThrows(IllegalStateException.class, new org.junit.jupiter.api.function.Executable() {
                @Override
                public void execute() {
                    journal.begin(UUID.randomUUID().toString(), UUID.randomUUID(), "world:1:64:1", 1L, 1.0D);
                }
            });
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs < 50L, "直接同步调用必须快速失败，实际 " + elapsedMs + "ms");
        } finally {
            ServerThreads.restore(previous);
        }
        closeQuietly(journal);
    }
}
