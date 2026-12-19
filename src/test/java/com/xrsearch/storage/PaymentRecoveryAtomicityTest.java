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
        VaultHook.setDebitVerifier(null);
        VaultHook.setRefundVerifier(null);
    }

    @AfterEach
    void stop() {
        VaultHook.setDebitVerifier(null);
        VaultHook.setRefundVerifier(null);
        clearVault();
        FakeBukkit.uninstall();
    }

    public static final class FakeVault {
        static volatile Path balanceFile;
        static volatile int depositMode = 0; // 0=ok, 1=false, 2=throw（未入账）, 3=入账后抛异常（结果未知）
        static volatile boolean withdrawOk = true;
        static volatile boolean withdrawThrowsAfterDebit = false;
        /** true 时 getBalance 抛异常，模拟经济插件读余额失败（P1-01 NaN 快照来源）。 */
        static volatile boolean balanceThrows = false;
        static volatile int withdrawCalls = 0;
        static volatile int depositCalls = 0;
        static volatile int depositSuccesses = 0;

        public double getBalance(OfflinePlayer player) {
            if (balanceThrows) {
                throw new IllegalStateException("injected balance failure");
            }
            return read();
        }

        public boolean has(OfflinePlayer player, double amount) {
            return read() >= amount;
        }

        public Response withdrawPlayer(OfflinePlayer player, double amount) {
            withdrawCalls++;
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
            if (depositMode == 3) {
                throw new IllegalStateException("injected deposit exception after credit");
            }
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
        FakeVault.balanceThrows = false;
        FakeVault.withdrawCalls = 0;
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
        // P1-01：WITHDRAWING 的余额差不足以作为扣费凭证 -> 不自动退款，进入人工对账队列。
        assertEquals(0, reopenedManager.recoverPendingClaims(), "WITHDRAWING 不得凭余额差自动退款");
        assertEquals(1, reopened.getStorage().pendingClaims().size(), "未决记录必须保留");
        assertEquals(0, FakeVault.depositCalls, "自动恢复不得调用退款");
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        String pendingOp = reopened.getStorage().pendingClaims().get(0).operationId;
        assertEquals(1, reopenedManager.pendingReconciliations().size(), "必须进入人工对账队列");
        assertTrue(reopenedManager.isPendingReconciliation(pendingOp));
        // 管理员确认“已扣费”后只退款一次。
        assertTrue(reopenedManager.resolveReconciliation(pendingOp, true, "test-admin"));
        assertEquals(100.0D, readBalance(balance), 0.0001D, "确认退款后净损失必须为 0");
        assertEquals(1, FakeVault.depositSuccesses, "只允许退款一次");
        assertTrue(reopened.getStorage().pendingClaims().isEmpty(), "确认退款后未决记录应清空");
        assertTrue(reopenedManager.pendingReconciliations().isEmpty());
        assertEquals(0, reopenedManager.recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses, "二次恢复不得重复退款");
        assertFalse(reopenedManager.resolveReconciliation(pendingOp, true, "test-admin"),
                "已处理的操作不得重复退款");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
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

        // PAID 写失败后 WAL 仍是 WITHDRAWING：恢复只能保留并排队，不能凭余额差退款。
        FakeVault.depositMode = 0;
        String pendingOp = pending.get(0).operationId;
        assertEquals(0, manager.recoverPendingClaims(), "WITHDRAWING 不得自动退款");
        assertTrue(manager.isPendingReconciliation(pendingOp));
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositCalls, "只有 startSearch 失败分支的那 1 次失败退款尝试");
        assertEquals(0, FakeVault.depositSuccesses);
        // 管理员确认已扣费：退款成功后才回滚。
        assertTrue(manager.resolveReconciliation(pendingOp, true, "test-admin"));
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(2, FakeVault.depositCalls, "失败尝试 + 一次成功确认退款");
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
        String pendingOp = plugin.getStorage().pendingClaims().get(0).operationId;
        assertEquals(0, manager.recoverPendingClaims(), "WITHDRAWING 不得自动退款");
        assertTrue(manager.isPendingReconciliation(pendingOp));
        // 人工对账时退款仍失败 -> 记录保持未决，可重试。
        FakeVault.depositMode = 2;
        assertFalse(manager.resolveReconciliation(pendingOp, true, "test-admin"));
        assertEquals(1, plugin.getStorage().pendingClaims().size());
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        assertTrue(manager.isPendingReconciliation(pendingOp));
        // P0-01 r8：REFUNDING 无 provider 回执时普通重试必须 fail-closed，不凭余额自动再次加款。
        FakeVault.depositMode = 0;
        assertFalse(manager.resolveReconciliation(pendingOp, true, "test-admin"),
                "无回执的 REFUNDING 不得凭余额自动重试 deposit");
        assertEquals(1, plugin.getStorage().pendingClaims().size());
        assertTrue(manager.isPendingReconciliation(pendingOp));
        // 管理员显式确认“未退款”后才允许重试一次，并写入 REFUNDED 终态。
        assertTrue(manager.confirmRefundNotCreditedAndRetry(pendingOp, "test-admin"),
                "人工确认未退款后应重试一次并写入终态");
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertFalse(manager.resolveReconciliation(pendingOp, true, "test-admin"));
        assertEquals(1, FakeVault.depositSuccesses);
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
        // WITHDRAWING（扣费抛异常）同样不可凭余额差自动退款，必须先人工确认。
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(1, plugin.getStorage().pendingClaims().size());
        assertEquals(0, FakeVault.depositCalls);
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        String pendingOp = plugin.getStorage().pendingClaims().get(0).operationId;
        assertTrue(manager.isPendingReconciliation(pendingOp));
        assertTrue(manager.resolveReconciliation(pendingOp, true, "test-admin"));
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertTrue(plugin.getStorage().pendingClaims().isEmpty());
        plugin.getStorage().close();
    }

    @Test
    void withdrawingCrashBeforeDebitStaysPendingUntilAdminWriteoff(@TempDir Path dir) throws Exception {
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
        SearchManager manager = reopened.getSearchManager();
        List<ClaimJournal.ClaimRecord> pending = reopened.getStorage().pendingClaims();
        assertEquals(1, pending.size());
        assertEquals(100.0D, pending.get(0).balanceBefore, 0.0001D,
                "operationId 经济账本必须跨进程保留扣费前余额");
        // P1-01 r9：无 provider 回执时“余额仍等于扣费前”也不是证据（可能已被外部入账掩盖），
        // 必须保持 WITHDRAWING 进入人工队列；只能由管理员显式确认未扣费后 writeoff。
        assertEquals(0, manager.recoverPendingClaims(),
                "无 provider 回执时 WITHDRAWING 不得凭余额相等自动回滚");
        assertEquals(1, reopened.getStorage().pendingClaims().size(), "未决记录必须保留");
        assertEquals(ClaimJournal.State.WITHDRAWING, reopened.getStorage().pendingClaims().get(0).state);
        assertTrue(manager.isPendingReconciliation(op), "WITHDRAWING 必须进入人工对账队列");
        assertEquals(0, FakeVault.depositCalls, "未确认状态不得调用 Vault 退款");
        assertEquals(0, FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);

        assertTrue(manager.resolveReconciliation(op, false, "test-admin"),
                "管理员确认未扣费后才允许 writeoff 回滚");
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertFalse(manager.isPendingReconciliation(op));
        assertEquals(100.0D, readBalance(balance), 0.0001D, "未扣费崩溃不得凭空退款");
        assertEquals(0, FakeVault.depositCalls, "未扣费不得调用 Vault 退款");
        assertEquals(0, FakeVault.depositSuccesses);
        assertEquals(0, manager.recoverPendingClaims(), "回滚后二次恢复幂等");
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

        // 余额恰好等于“扣费后”也不作为唯一凭证：P1-01 要求人工确认后才退款，且只退一次。
        writeBalance(balance, 87.5D);
        assertEquals(0, reopened.getSearchManager().recoverPendingClaims(),
                "余额差不得作为自动退款的唯一凭证");
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertEquals(0, FakeVault.depositCalls);
        String pendingOp = reopened.getStorage().pendingClaims().get(0).operationId;
        assertTrue(reopened.getSearchManager().isPendingReconciliation(pendingOp));
        assertTrue(reopened.getSearchManager().resolveReconciliation(pendingOp, true, "test-admin"));
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, FakeVault.depositSuccesses);
        assertEquals(0, reopened.getSearchManager().recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses, "二次恢复不得重复退款");
        reopened.getStorage().close();
    }

    @Test
    void balanceReadFailureFailsClosedWithoutWithdrawingOrDebit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        FakeVault.balanceThrows = true;
        TestFixtures.writeLootTable(dir, "civilian", withCost());
        XrSearchContext plugin = TestFixtures.createPlugin(dir, economySnapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("NoBalance", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 87, 64, 87, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);

        // P1-01：扣费前余额读不到时 fail-closed —— 不写 WITHDRAWING、不扣费、不出现未决记录。
        assertFalse(manager.startSearch(player, point), "无法读取扣费前余额时必须中止本次领奖");
        assertEquals(0, FakeVault.withdrawCalls, "fail-closed 不得调用 Vault 扣费");
        assertEquals(0, FakeVault.depositCalls);
        assertTrue(plugin.getStorage().pendingClaims().isEmpty(),
                "fail-closed 不得把 NaN 快照写成 WITHDRAWING 未决记录");
        assertTrue(manager.pendingReconciliations().isEmpty());
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额不得变化");
        plugin.getStorage().close();
    }

    @Test
    void nanWithdrawingSnapshotNeverRefundsAndWaitsForAdmin(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        UUID owner = UUID.randomUUID();
        String op = "nan-snapshot-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, owner, "world:9:64:9", System.currentTimeMillis(), 12.5D));
        // 旧版本会写下 WITHDRAWING + 无第 7 列（NaN）；模拟这种历史 WAL 在崩溃后的恢复。
        assertTrue(storage.markClaimWithdrawingNow(op, Double.NaN));
        storage.close();

        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "NaN 快照不得自动退款");
        assertEquals(0, FakeVault.depositCalls, "未知余额绝不调用 deposit");
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额不得变化");
        assertEquals(1, reopened.getStorage().pendingClaims().size(), "未决记录必须保留");
        assertTrue(Double.isNaN(reopened.getStorage().pendingClaims().get(0).balanceBefore),
                "NaN 快照必须原样保留，不能伪造扣费证据");
        assertEquals(1, manager.pendingReconciliations().size(), "必须进入人工对账队列");
        assertTrue(manager.isPendingReconciliation(op));

        // 管理员核销（确认未扣费）后只回滚 WAL，不产生任何经济动作。
        assertTrue(manager.resolveReconciliation(op, false, "test-admin"));
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(0, FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertFalse(manager.resolveReconciliation(op, false, "test-admin"), "重复核销必须被拒绝");
        assertEquals(0, FakeVault.depositCalls);
        reopened.getStorage().close();
    }

    @Test
    void externalTransactionMismatchNeverAutoRefunds(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        UUID owner = UUID.randomUUID();
        String op = "external-tx-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, owner, "world:10:64:10", System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D));
        storage.close();

        // 崩溃后玩家在别的系统花了 30：余额 70 既不等于扣费前 100，也不等于扣费后 87.5。
        writeBalance(balance, 70.0D);
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "外部交易不得触发自动退款");
        assertEquals(0, FakeVault.depositCalls, "余额不匹配时绝不 deposit");
        assertEquals(70.0D, readBalance(balance), 0.0001D);
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertTrue(manager.isPendingReconciliation(op));
        // 管理员核销后余额保持 70（外部交易不被插件补贴）。
        assertTrue(manager.resolveReconciliation(op, false, "test-admin"));
        assertEquals(70.0D, readBalance(balance), 0.0001D);
        assertEquals(0, FakeVault.depositCalls);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        reopened.getStorage().close();
    }

    @Test
    void unknownBalanceDuringRecoveryKeepsRecordPending(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String op = "recovery-unknown-balance-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, UUID.randomUUID(), "world:11:64:11",
                System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D));
        storage.close();

        installVault(balance);
        FakeVault.balanceThrows = true;
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "恢复期余额读不到时必须保留未决");
        assertEquals(0, FakeVault.depositCalls);
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertTrue(manager.isPendingReconciliation(op));
        // P1-01 r9：余额恢复可读且等于扣费前也不是未扣费证据；仍须人工确认未扣费后 writeoff。
        FakeVault.balanceThrows = false;
        assertEquals(0, manager.recoverPendingClaims(),
                "余额恢复可读且相等不得触发自动回滚");
        assertEquals(0, FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertTrue(manager.isPendingReconciliation(op));
        assertTrue(manager.resolveReconciliation(op, false, "test-admin"));
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertFalse(manager.isPendingReconciliation(op));
        assertEquals(0, FakeVault.depositCalls);
        assertEquals(0, manager.recoverPendingClaims());
        reopened.getStorage().close();
    }

    @Test
    void providerReceiptDecidesDebitWithoutBalanceGuess(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String refundedOp = "receipt-true-" + UUID.randomUUID();
        String notDebitedOp = "receipt-false-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(refundedOp, UUID.randomUUID(), "world:12:64:12",
                System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(refundedOp, 100.0D));
        assertTrue(storage.beginClaimNow(notDebitedOp, UUID.randomUUID(), "world:13:64:13",
                System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(notDebitedOp, 100.0D));
        storage.close();

        installVault(balance);
        VaultHook.setDebitVerifier(new VaultHook.DebitVerifier() {
            @Override
            public Boolean debited(String operationId) {
                if (refundedOp.equals(operationId)) {
                    return Boolean.TRUE;
                }
                if (notDebitedOp.equals(operationId)) {
                    return Boolean.FALSE;
                }
                return null;
            }
        });
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        // 回执 TRUE 的记录按确认扣费退款一次；回执 FALSE 的记录只回滚不退款。
        assertEquals(2, manager.recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses, "只有回执确认已扣费的记录才退款");
        // 100 + 12.5：回执 TRUE 的那条按“确认已扣费”退款一次，回执 FALSE 的那条不动钱包。
        assertEquals(112.5D, readBalance(balance), 0.0001D);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertTrue(manager.pendingReconciliations().isEmpty());
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(1, FakeVault.depositSuccesses, "二次恢复不得重复退款");
        VaultHook.setDebitVerifier(null);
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
