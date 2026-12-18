package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-02：扣费与 WAL 的崩溃原子性、Vault 未就绪时保留未决、退款失败可重试、
 * 重复恢复不重复退款/发奖。
 */
class PaymentRecoveryAtomicityTest {

    @BeforeEach
    void boot() {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
        clearVault();
    }

    @AfterEach
    void stop() {
        clearVault();
        FakeBukkit.uninstall();
    }

    public static final class FakeVault {
        static volatile Path balanceFile;
        static volatile int depositMode = 0; // 0=ok, 1=false, 2=throw
        static volatile boolean withdrawOk = true;
        static volatile boolean withdrawThrowsAfterDebit = false;
        static volatile int depositCalls = 0;
        static volatile int depositSuccesses = 0;

        public double getBalance(OfflinePlayer player) {
            return read();
        }

        public boolean has(OfflinePlayer player, double amount) {
            return read() >= amount;
        }

        public Response withdrawPlayer(OfflinePlayer player, double amount) {
            if (!withdrawOk) {
                return new Response(false);
            }
            double next = read() - amount;
            write(next);
            if (withdrawThrowsAfterDebit) {
                throw new IllegalStateException("injected withdraw exception after debit");
            }
            return new Response(true);
        }

        public Response depositPlayer(OfflinePlayer player, double amount) {
            depositCalls++;
            if (depositMode == 2) {
                throw new IllegalStateException("injected deposit failure");
            }
            if (depositMode == 1) {
                return new Response(false);
            }
            write(read() + amount);
            depositSuccesses++;
            return new Response(true);
        }

        static double read() {
            try {
                return Double.parseDouble(new String(Files.readAllBytes(balanceFile),
                        StandardCharsets.UTF_8).trim());
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }

        static void write(double value) {
            try {
                Files.write(balanceFile, (Double.toString(value) + "\n").getBytes(StandardCharsets.UTF_8));
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }
    }

    public static final class Response {
        private final boolean success;
        Response(boolean success) {
            this.success = success;
        }
        public boolean transactionSuccess() {
            return success;
        }
    }

    private static void installVault(Path balanceFile) throws Exception {
        FakeVault.balanceFile = balanceFile;
        FakeVault.depositMode = 0;
        FakeVault.withdrawOk = true;
        FakeVault.withdrawThrowsAfterDebit = false;
        FakeVault.depositCalls = 0;
        FakeVault.depositSuccesses = 0;
        Method getBalance = FakeVault.class.getMethod("getBalance", OfflinePlayer.class);
        Method has = FakeVault.class.getMethod("has", OfflinePlayer.class, double.class);
        Method withdraw = FakeVault.class.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
        Method deposit = FakeVault.class.getMethod("depositPlayer", OfflinePlayer.class, double.class);
        Method success = Response.class.getMethod("transactionSuccess");
        setStatic("economy", new FakeVault());
        setStatic("getBalance", getBalance);
        setStatic("has", has);
        setStatic("withdraw", withdraw);
        setStatic("deposit", deposit);
        setStatic("success", success);
    }

    private static void clearVault() {
        try {
            setStatic("economy", null);
            setStatic("getBalance", null);
            setStatic("has", null);
            setStatic("withdraw", null);
            setStatic("deposit", null);
            setStatic("success", null);
        } catch (Throwable ignored) {
            // ignore
        }
    }

    private static void setStatic(String name, Object value) throws Exception {
        Field field = VaultHook.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static void writeBalance(Path file, double value) throws Exception {
        Files.write(file, (Double.toString(value) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static double readBalance(Path file) throws Exception {
        return Double.parseDouble(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    private static void markWithdrawingIfSupported(Storage storage, String op) throws Exception {
        try {
            Method method = storage.getClass().getMethod("markClaimWithdrawingNow", String.class);
            assertTrue(Boolean.TRUE.equals(method.invoke(storage, op)), "进入扣费前必须持久化 WITHDRAWING");
        } catch (NoSuchMethodException absentOnBaseline) {
            // 基线版本没有 WITHDRAWING 状态；后续金额断言会稳定失败并成为修复前日志。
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
            // 基线版本没有专用执行器与 close。
        }
    }

    /** 可注入指定状态写失败的 ClaimJournal；基线缺失时返回标准实例并由测试断言暴露。 */
    private static ClaimJournal replaceJournal(Storage storage, Path dataDir, final String failState)
            throws Exception {
        Field field = YamlStorage.class.getDeclaredField("claimJournal");
        field.setAccessible(true);
        ClaimJournal old = (ClaimJournal) field.get(storage);
        closeQuietly(old);
        File file = dataDir.resolve("claims.journal").toFile();
        try {
            Constructor<ClaimJournal> ctor = ClaimJournal.class.getDeclaredConstructor(
                    File.class, java.util.logging.Logger.class, Consumer.class);
            ctor.setAccessible(true);
            Consumer<String> hook = new Consumer<String>() {
                @Override
                public void accept(String operation) {
                    if (operation != null && operation.contains(failState)) {
                        throw new IllegalStateException("injected WAL failure: " + operation);
                    }
                }
            };
            ClaimJournal journal = ctor.newInstance(file, null, hook);
            field.set(storage, journal);
            return journal;
        } catch (NoSuchMethodException absent) {
            return (ClaimJournal) field.get(storage);
        }
    }

    @Test
    void chargeCrashBeforePaidRecoversNetZeroAndNoDuplicateRefund(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("CrashCharge", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 81, 64, 81, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        Storage storage = plugin.getStorage();
        String op = "crash-charge-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        assertTrue(storage.beginClaimNow(op, player.getUniqueId(), point.key(), now, 12.5D));
        markWithdrawingIfSupported(storage, op);
        // 真实扣费发生，但在写 PAID 之前进程“崩溃”：磁盘状态停留在 WITHDRAWING/未决。
        assertTrue(VaultHook.withdraw(player, 12.5D), "模拟真实 Vault 扣费应成功");
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        storage.close();

        // 新进程重启：重新打开同一目录，读取未决 WAL 并恢复。
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager reopenedManager = reopened.getSearchManager();
        assertEquals(1, reopened.getStorage().pendingClaims().size(),
                "扣费后崩溃必须留下可恢复的未决记录");
        int recovered = reopenedManager.recoverPendingClaims();
        assertEquals(1, recovered);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty(), "恢复后未决记录应清空");
        assertEquals(100.0D, readBalance(balance), 0.0001D, "扣费后崩溃恢复净损失必须为 0");
        assertEquals(1, FakeVault.depositSuccesses, "只允许退款一次");
        int again = reopenedManager.recoverPendingClaims();
        assertEquals(0, again);
        assertEquals(1, FakeVault.depositSuccesses, "二次恢复不得重复退款");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        reopened.getStorage().close();
    }

    @Test
    void vaultMissingKeepsPendingAndRetriesOnlyWhenAvailable(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 95.0D);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        UUID owner = UUID.randomUUID();
        String op = "paid-vault-missing-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        assertTrue(storage.beginClaimNow(op, owner, "world:2:64:2", now, 5.0D));
        markWithdrawingIfSupported(storage, op);
        assertTrue(storage.markClaimPaidNow(op));

        // Vault 尚未初始化/未安装：绝不能把“未启用”当成退款成功而删除记录。
        clearVault();
        int recovered = manager.recoverPendingClaims();
        assertEquals(0, recovered);
        assertEquals(1, storage.pendingClaims().size(),
                "Vault 未启用时必须保留 PAID 未决记录等待重试");
        assertEquals(ClaimJournal.State.PAID, storage.pendingClaims().get(0).state);
        assertEquals(95.0D, readBalance(balance), 0.0001D, "Vault 不可用时余额不得变化");

        // Vault 可用后重试：确认退款回执成功才回滚。
        installVault(balance);
        recovered = manager.recoverPendingClaims();
        assertEquals(1, recovered);
        assertTrue(storage.pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);

        // 再次恢复幂等：不重复退款。
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        storage.close();
    }

    @Test
    void markPaidFailureOnlyRollsBackAfterRefundReceiptSuccess(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        replaceJournal(plugin.getStorage(), dir, "PAID");
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("PaidFail", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 82, 64, 82, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);

        // 扣费成功但 PAID 写失败；退款也失败 -> 必须保留未决记录，不得回滚丢单。
        FakeVault.depositMode = 1;
        assertFalse(manager.startSearch(player, point), "PAID 落盘失败时不得打开界面");
        assertEquals(95.0D, readBalance(balance), 0.0001D, "玩家已实际扣费");
        List<ClaimJournal.ClaimRecord> pending = plugin.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "退款失败必须保留未决记录供恢复重试");
        assertTrue("WITHDRAWING".equals(pending.get(0).state.name())
                || "PAID".equals(pending.get(0).state.name()),
                "保留状态必须是可恢复的已扣费/扣费中状态: " + pending.get(0).state);

        // Vault 恢复后退款成功 -> 这次可以回滚；再次恢复不得重复退款。
        FakeVault.depositMode = 0;
        assertEquals(1, manager.recoverPendingClaims());
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(2, FakeVault.depositCalls, "一次失败尝试 + 一次成功重试");
        assertEquals(1, FakeVault.depositSuccesses);
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses);
        plugin.getStorage().close();
    }

    @Test
    void markPaidFailureAndRefundSuccessRollsBackWithoutStalePending(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        replaceJournal(plugin.getStorage(), dir, "PAID");
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("PaidFailRefundOk", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 83, 64, 83, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeVault.depositMode = 0;
        assertFalse(manager.startSearch(player, point));
        assertTrue(plugin.getStorage().pendingClaims().isEmpty(),
                "退款回执成功后应回滚，不能留下已退款的未决记录");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        plugin.getStorage().close();
    }

    @Test
    void markPaidFailureWithRefundExceptionRetainsPendingForRetry(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        replaceJournal(plugin.getStorage(), dir, "PAID");
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("PaidFailThrow", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 84, 64, 84, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeVault.depositMode = 2;
        assertFalse(manager.startSearch(player, point));
        assertEquals(1, plugin.getStorage().pendingClaims().size(),
                "退款异常不得无条件回滚，必须保留未决记录");
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        FakeVault.depositMode = 0;
        assertEquals(1, manager.recoverPendingClaims());
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        plugin.getStorage().close();
    }

    @Test
    void activeSessionPendingClaimIsNotStolenByRecoveryRetry(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("ActiveClaim", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 85, 64, 85, Material.CHEST);
        SearchPoint activePoint = manager.link(block, "civilian", "");
        assertNotNull(activePoint);
        assertTrue(manager.startSearch(player, activePoint));
        assertEquals(1, plugin.getStorage().pendingClaims().size());
        // 启动恢复重试线程与在线会话并发时必须跳过仍活跃的 operationId，不得中途退款/回滚。
        assertEquals(0, manager.recoverPendingClaims(), "在线会话的未决记录不得被恢复线程抢走");
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        assertEquals(0, FakeVault.depositSuccesses);
        assertEquals(ClaimJournal.State.PAID, plugin.getStorage().pendingClaims().get(0).state);
        // 模拟进程直接退出（不结束会话）：新实例没有活跃会话，恢复退款一次。
        plugin.getStorage().close();
        XrSearchContext reopened = TestFixtures.createPlugin(dir, economySnapshot());
        assertEquals(1, reopened.getSearchManager().recoverPendingClaims());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        reopened.getStorage().close();
    }

    @Test
    void withdrawExceptionKeepsWithdrawingPendingAndRecoversAfterConfirmedRefund(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        FakeVault.withdrawThrowsAfterDebit = true;
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("WithdrawUnknown", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 86, 64, 86, Material.CHEST);
        SearchPoint unknownPoint = manager.link(block, "civilian", "");
        assertNotNull(unknownPoint);
        assertFalse(manager.startSearch(player, unknownPoint));
        assertEquals(95.0D, readBalance(balance), 0.0001D, "银行侧实际已扣款");
        List<ClaimJournal.ClaimRecord> pending = plugin.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "扣费结果未知必须保留未决记录");
        assertEquals(ClaimJournal.State.WITHDRAWING, pending.get(0).state);
        assertEquals(1, manager.recoverPendingClaims());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        plugin.getStorage().close();
    }

    @Test
    void withdrawingCrashBeforeDebitRollsBackWithoutRefund(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        UUID owner = UUID.randomUUID();
        String op = "before-debit-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        assertTrue(storage.beginClaimNow(op, owner, "world:7:64:7", now, 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D),
                "进入扣费前必须持久化 WITHDRAWING 与扣费前余额快照");
        // 模拟 WITHDRAWING 落盘后、Vault 实际扣费调用前进程崩溃：余额仍是 100。
        storage.close();

        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        List<ClaimJournal.ClaimRecord> pending = reopened.getStorage().pendingClaims();
        assertEquals(1, pending.size());
        assertEquals(100.0D, pending.get(0).balanceBefore, 0.0001D,
                "operationId 经济账本必须跨进程保留扣费前余额");
        assertEquals(1, reopened.getSearchManager().recoverPendingClaims());
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D, "未扣费崩溃不得凭空退款");
        assertEquals(0, FakeVault.depositCalls, "未扣费不得调用 Vault 退款");
        assertEquals(0, FakeVault.depositSuccesses);
        reopened.getStorage().close();
    }

    @Test
    void withdrawingUnknownBalanceKeepsPendingUntilConfirmed(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        UUID owner = UUID.randomUUID();
        String op = "unknown-balance-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        assertTrue(storage.beginClaimNow(op, owner, "world:8:64:8", now, 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D));
        storage.close();

        // 崩溃后发生外部经济操作：余额 70 与“扣费前 100 / 已扣费 87.5”都不匹配，
        // 无法确认经济状态时必须保留未决记录，不得猜测退款或删除记录。
        writeBalance(balance, 70.0D);
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        assertEquals(0, reopened.getSearchManager().recoverPendingClaims());
        assertEquals(1, reopened.getStorage().pendingClaims().size(), "无法确认经济状态必须保留未决记录");
        assertEquals(0, FakeVault.depositCalls, "未知余额不得盲退");
        assertEquals(70.0D, readBalance(balance), 0.0001D);

        // 经济状态重新可确认（余额回到已扣费 87.5）后重试成功退款一次。
        writeBalance(balance, 87.5D);
        assertEquals(1, reopened.getSearchManager().recoverPendingClaims());
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertEquals(0, reopened.getSearchManager().recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses, "二次恢复不得重复退款");
        reopened.getStorage().close();
    }

    private static String withCost() {
        return TestFixtures.simpleTable("civilian", Material.DIAMOND, 100).replace("enabled: true\n",
                "enabled: true\ncost: 5.0\n");
    }

    private static com.xrsearch.config.SettingsSnapshot economySnapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(com.xrsearch.config.Settings settings) {
                settings.economyEnabled = true;
                settings.progressDisplay = "NONE";
                settings.slotProgressEnabled = false;
                settings.cancelMoveDistance = 0.0D;
            }
        });
    }
}
