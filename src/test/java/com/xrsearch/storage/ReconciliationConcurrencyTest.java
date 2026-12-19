package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.SearchManager;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.OfflinePlayer;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-01（第五轮评审阻断项）：人工对账的并发互斥与持久化退款状态机。
 * <p>
 * 覆盖四条验收边界：
 * <ol>
 *   <li>同一 operationId 并发 16 次 {@code resolveReconciliation(refund=true)} 时 Vault deposit 恰好 1 次；</li>
 *   <li>REFUNDED 终态写入失败（WAL hook 抛错）后记录保持持久化 REFUNDING，重试只核对余额补写终态，不得二次 deposit；</li>
 *   <li>deposit 成功但 REFUNDED 终态未落盘时“崩溃”，重启恢复只能核对余额/回执后补写终态，绝不再次加款；</li>
 *   <li>并发 refund / writeoff 只有一方成功，另一方失败且不产生任何经济副作用。</li>
 * </ol>
 */
class ReconciliationConcurrencyTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000123");
    private static final String POINT_KEY = "world:20:64:20";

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

    /**
     * 模拟已进入扣费但尚未收到 PAID 回执的未决记录：扣费前余额 100，扣除 12.5 后余额 87.5，
     * WAL 停留在 WITHDRAWING（真实崩溃窗口的磁盘状态）。
     */
    private static String seedWithdrawing(Storage storage, double balanceBefore, double cost) {
        String op = "recon-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, OWNER, POINT_KEY, System.currentTimeMillis(), cost),
                "WAL 必须成功写入 BEGIN");
        assertTrue(storage.markClaimWithdrawingNow(op, balanceBefore), "WAL 必须成功写入 WITHDRAWING");
        return op;
    }

    @Test
    void concurrentRefundDepositsExactlyOnce(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        final int threads = 16;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger succeeded = new AtomicInteger();
        final List<Throwable> failures = Collections.synchronizedList(new ArrayList<Throwable>());
        for (int i = 0; i < threads; i++) {
            final String actor = "admin-" + i;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        start.await();
                        if (manager.resolveReconciliation(op, true, actor)) {
                            succeeded.incrementAndGet();
                        }
                    } catch (Throwable failure) {
                        failures.add(failure);
                    } finally {
                        done.countDown();
                    }
                }
            });
        }
        try {
            assertTrue(ready.await(10L, TimeUnit.SECONDS), "并发线程必须全部就绪");
            start.countDown();
            assertTrue(done.await(30L, TimeUnit.SECONDS), "并发对账必须在超时前结束");
        } finally {
            pool.shutdownNow();
        }

        assertTrue(failures.isEmpty(), "并发对账不得抛出异常: " + failures);
        assertEquals(1, succeeded.get(), "同一 operationId 只能有一个线程完成退款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "Vault deposit 必须恰好 1 次");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额只能加回一次");
        assertTrue(storage.pendingClaims().isEmpty(), "退款终态后不得残留未决记录");
        assertTrue(manager.pendingReconciliations().isEmpty(), "退款终态后不得残留对账队列项");
        assertFalse(manager.resolveReconciliation(op, true, "late-admin"), "已终态记录不得重复退款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void terminalStateWriteFailureRetriesWithoutSecondDeposit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        replaceJournal(plugin.getStorage(), dir, "REFUNDED");
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "REFUNDED 终态写入失败时不得报告对账成功");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses,
                "退款资金动作只允许发生一次");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size(), "终态写入失败必须保留未决记录");
        assertEquals("REFUNDING", pending.get(0).state.name(),
                "调用 Vault.deposit 前必须先持久化 REFUNDING 意图，终态失败后必须停留在 REFUNDING");
        assertTrue(manager.isPendingReconciliation(op), "未终态记录仍需留在人工对账队列");

        // P0-01（r8 fail-closed）：无 provider 回执时不得凭余额补写终态，也不得再次 deposit。
        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "无回执时重试必须保持未决，不能凭余额自动补写终态");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "重试不得第二次调用 deposit");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额不得变化");
        // 管理员显式确认资金已到账：只补写 REFUNDED 终态，不再加款。
        assertTrue(confirmCredited(manager, op, "auditor"),
                "显式人工确认已到账必须补写 REFUNDED 终态");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "人工确认不得再次调用 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额不得被重复加款");
        assertTrue(storage.pendingClaims().isEmpty());
        assertFalse(manager.resolveReconciliation(op, true, "admin"), "终态后再次对账必须被拒绝");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void crashAfterDepositBeforeTerminalStateDoesNotRefundAgainOnRestart(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        replaceJournal(plugin.getStorage(), dir, "REFUNDED");
        Storage storage = plugin.getStorage();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        assertFalse(plugin.getSearchManager().resolveReconciliation(op, true, "admin"));
        assertEquals(100.0D, readBalance(balance), 0.0001D,
                "模拟 deposit 已成功但 REFUNDED 终态未落盘");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        storage.close(); // 模拟进程在补写终态前崩溃，只剩 WAL 磁盘状态

        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(),
                "P0-01 r8：无 provider 回执时重启恢复必须 fail-closed，不得仅凭余额写终态");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "重启恢复不得对已发起退款的 REFUNDING 记录再次加款");
        assertEquals(100.0D, readBalance(balance), 0.0001D, "重启后余额不得再次增加");
        assertEquals("REFUNDING", reopened.getStorage().pendingClaims().get(0).state.name());
        assertTrue(manager.isPendingReconciliation(op), "重启未决 REFUNDING 必须进入人工对账队列");
        assertEquals(0, manager.recoverPendingClaims(), "二次恢复仍不得自动决策");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertTrue(confirmCredited(manager, op, "auditor"), "人工确认已到账后只补终态");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "补终态不得再次加款");
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(0, manager.recoverPendingClaims(), "终态后恢复无动作");
        assertFalse(manager.resolveReconciliation(op, true, "admin"), "终态记录不得被管理员再次退款");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        reopened.getStorage().close();
    }

    @Test
    void concurrentRefundAndWriteoffOnlyOneWins(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        final int perKind = 8;
        final int threads = perKind * 2;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicInteger refundWins = new AtomicInteger();
        final AtomicInteger writeoffWins = new AtomicInteger();
        final List<Throwable> failures = Collections.synchronizedList(new ArrayList<Throwable>());
        for (int i = 0; i < threads; i++) {
            final boolean refund = i < perKind;
            final String actor = (refund ? "refund-admin-" : "writeoff-admin-") + i;
            pool.execute(new Runnable() {
                @Override
                public void run() {
                    ready.countDown();
                    try {
                        start.await();
                        if (manager.resolveReconciliation(op, refund, actor)) {
                            if (refund) {
                                refundWins.incrementAndGet();
                            } else {
                                writeoffWins.incrementAndGet();
                            }
                        }
                    } catch (Throwable failure) {
                        failures.add(failure);
                    } finally {
                        done.countDown();
                    }
                }
            });
        }
        try {
            assertTrue(ready.await(10L, TimeUnit.SECONDS));
            start.countDown();
            assertTrue(done.await(30L, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertTrue(failures.isEmpty(), "并发 refund/writeoff 不得抛出异常: " + failures);
        assertEquals(1, refundWins.get() + writeoffWins.get(),
                "同一 operationId 的 refund/writeoff 只能有一个成功");
        assertTrue(storage.pendingClaims().isEmpty(), "胜出方处理后不得残留未决记录");
        if (refundWins.get() == 1) {
            assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                    "退款胜出时 deposit 恰好 1 次");
            assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
            assertEquals(100.0D, readBalance(balance), 0.0001D);
        } else {
            assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                    "核销胜出时不得调用 deposit");
            assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
            assertEquals(87.5D, readBalance(balance), 0.0001D);
        }
        assertFalse(manager.resolveReconciliation(op, true, "late-admin"));
        assertFalse(manager.resolveReconciliation(op, false, "late-admin"));
        storage.close();
    }

    @Test
    void refundingIntentWriteFailureNeverCallsDeposit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        replaceJournal(plugin.getStorage(), dir, "REFUNDING");
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // REFUNDING 意图没有成功落盘：绝不能调用 Vault.deposit，记录必须保持原状态。
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "REFUNDING 意图未持久化时不得调用 deposit");
        assertEquals(87.5D, readBalance(balance), 0.0001D, "未取得唯一退款权时余额不得变化");
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals("WITHDRAWING", pending.get(0).state.name(), "意图写失败必须保持 WITHDRAWING 原状态");

        // WAL 恢复后重试：此时才持久化 REFUNDING、退款并写终态。
        assertTrue(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }

    @Test
    void depositFailureAfterRefundingKeepsIntentAndRecoveryRetriesOnce(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name(),
                "deposit 失败后必须保留 REFUNDING 意图而不是回滚到 WITHDRAWING");
        assertFalse(manager.resolveReconciliation(op, false, "admin"),
                "REFUNDING 状态不得被核销回滚，避免丢失已发起的退款意图");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);

        // P0-01 r8：余额回到退款前快照也不能作为自动重试依据，必须 fail-closed 等待人工/回执。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertEquals(0, manager.recoverPendingClaims(), "无回执时恢复不得凭余额自动重试 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        assertTrue(manager.isPendingReconciliation(op));
        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "无回执时管理员普通重试也必须 fail-closed");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        // 显式人工确认“未退款”后，才允许重试一次 deposit 并写终态。
        assertTrue(confirmNotCredited(manager, op, "auditor"), "人工确认未退款后应重试一次并终态");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "二次恢复不得重复加款");
        storage.close();
    }

    @Test
    void unknownRefundingSnapshotWaitsForProviderReceipt(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // 退款前余额快照读取失败（NaN）且第一次 deposit 未成功 => REFUNDING + NaN 快照。
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = true;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        ClaimJournal.ClaimRecord pending = storage.pendingClaims().get(0);
        assertEquals("REFUNDING", pending.state.name());
        assertTrue(Double.isNaN(pending.balanceBeforeRefund), "余额读取失败时应持久化 NaN 快照");

        // 无回执、快照未知：保持未决，既不自动退款也不写终态。
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "未知余额不得盲目重试 deposit");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 管理员/恢复只能依赖 provider 幂等回执变更状态：回执 TRUE => 补写终态且不再加款。
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.TRUE;
            }
        });
        assertTrue(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "回执确认已退款不得再次 deposit");
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }

    @Test
    void providerReceiptFalseAllowsExactlyOneRetryDeposit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = true;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertTrue(Double.isNaN(storage.pendingClaims().get(0).balanceBeforeRefund));

        // provider 明确回执“未退款”：允许重试一次 deposit；之后终态落盘，后续恢复不再加款。
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.FALSE;
            }
        });
        assertTrue(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void depositExceptionAfterCreditWithReadableBalanceMarksRefunded(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // P0-01 r8：调用抛异常（结果未知）时即使余额恰等于“退款前 + 金额”，也不得自动写终态。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 3;
        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "结果未知且无 provider 回执时必须 fail-closed，不得凭余额自动确认");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name(),
                "未知结果必须保留 REFUNDING 未决");
        assertTrue(manager.isPendingReconciliation(op), "未决记录必须保留在对账队列");
        assertEquals(0, manager.recoverPendingClaims(), "恢复也不得凭余额自动决策");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertTrue(confirmCredited(manager, op, "auditor"), "人工确认已到账后只补写终态");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "终态后不得再次 deposit");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(manager.pendingReconciliations().isEmpty());
        assertFalse(manager.resolveReconciliation(op, true, "late-admin"));
        storage.close();
    }

    @Test
    void depositExceptionAfterCreditUnknownBalanceWaitsForReceipt(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // 退款前快照为 NaN、入账后抛异常且余额读取仍失败：无回执时只能保持 REFUNDING，不得自动退款或落终态。
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = true;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 3;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D, "FakeVault 实际已入账一次");
        ClaimJournal.ClaimRecord pending = storage.pendingClaims().get(0);
        assertEquals("REFUNDING", pending.state.name());
        assertTrue(Double.isNaN(pending.balanceBeforeRefund));

        // 余额恢复可读但快照 NaN：仍无法判定，保持未决且不调用 deposit。
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // provider 回执 TRUE：补写终态且余额不再变化。
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.TRUE;
            }
        });
        assertEquals(1, manager.recoverPendingClaims(), "回执 TRUE 应补写 REFUNDED 终态");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "回执确认已退款不得再次 deposit");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }

    @Test
    void externalTransactionMismatchDuringRefundingStaysPending(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        replaceJournal(storage, dir, "REFUNDED");

        // deposit 已成功一次，但 REFUNDED 终态写入失败 => 记录保持 REFUNDING。
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 外部经济交易把余额改到既不是退款前也不是退款后的数值：恢复与管理员重试都不得动账。
        writeBalance(balance, 95.0D);
        assertEquals(0, manager.recoverPendingClaims(), "余额不匹配时恢复不得做任何决定");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "余额不匹配不得再次 deposit");
        assertEquals(95.0D, readBalance(balance), 0.0001D, "外部交易余额不得被覆盖");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        assertTrue(manager.isPendingReconciliation(op), "不匹配记录必须保留在人工对账队列");

        assertFalse(manager.resolveReconciliation(op, true, "admin"), "不匹配时管理员重试也不得盲目加款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(95.0D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        storage.close();
    }

    @Test
    void providerReceiptOverridesExternalTransactionForRefunding(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        replaceJournal(storage, dir, "REFUNDED");

        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 外部交易恰好把余额花回“退款前快照”数值；此时 provider 回执优先，必须只补终态、不加款。
        writeBalance(balance, 87.5D);
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.TRUE;
            }
        });
        assertEquals(1, manager.recoverPendingClaims(), "provider 回执 TRUE 应优先于余额快照");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "回执确认已退款不得再次 deposit");
        assertEquals(87.5D, readBalance(balance), 0.0001D, "恢复只补写终态，不得改变余额");
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(manager.pendingReconciliations().isEmpty());
        storage.close();
    }

    @Test
    void terminalWriteFailureThenExternalSpendEqualToCostNeverRefundsAgain(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        replaceJournal(plugin.getStorage(), dir, "REFUNDED");
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 场景 A：外部正常消费恰好等于退款金额，余额回到 87.5（等于退款前快照）。
        writeBalance(balance, 87.5D);
        assertEquals(0, manager.recoverPendingClaims(),
                "恢复不得因余额恰好回到退款前而再次 deposit 或自动落终态");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "外部交易相等值不得触发第二次 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D, "余额不得被第二次加款拉回 100");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name(),
                "无回执时必须保持 REFUNDING 未决");
        assertTrue(manager.isPendingReconciliation(op));
        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "管理员普通重试同样不能凭余额猜测");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertTrue(confirmCredited(manager, op, "auditor"),
                "显式确认已到账后只补终态不再加款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(manualAuditContains(dir, op, "confirm-credited", "auditor"),
                "人工核对结果必须写入可追溯审计文件");
        storage.close();
    }

    @Test
    void depositExplicitFailureThenExternalIncomeEqualThresholdStaysPending(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 场景 B：退款明确返回失败后，外部无关收入恰好把余额补到 balanceBeforeRefund + cost。
        writeBalance(balance, 100.0D);
        assertEquals(0, manager.recoverPendingClaims(),
                "外部收入恰好等于阈值不得被自动写为 REFUNDED");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(1, storage.pendingClaims().size(), "不得清空未决记录");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name(),
                "未成功退款的操作必须保持 REFUNDING 可人工/回执处置");
        assertTrue(manager.isPendingReconciliation(op), "必须保留在人工对账队列");
        assertFalse(manager.resolveReconciliation(op, true, "admin"),
                "管理员普通重试也不得凭余额写终态或再次加款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 显式确认未退款后才允许重试一次；本次人工决定必须可审计。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertTrue(confirmNotCredited(manager, op, "auditor"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(manualAuditContains(dir, op, "confirm-not-credited", "auditor"));
        storage.close();
    }

    @Test
    void samePlayerTwoRefundingOneSucceedsOneFailsNoCrossAttribution(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 75.0D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String opOne = seedWithdrawing(storage, 100.0D, 12.5D);
        String opTwo = seedWithdrawing(storage, 87.5D, 12.5D);

        // 第一笔退款成功：余额 75 -> 87.5。
        assertTrue(manager.resolveReconciliation(opOne, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().size() == 1);
        assertEquals(opTwo, storage.pendingClaims().get(0).operationId);

        // 第二笔同金额退款明确失败：REFUNDING 保留，余额仍 87.5。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(opTwo, true, "admin"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 外部收入让总余额恰好等于第二笔的 balanceBeforeRefund + cost（100）；不得把第一笔的入账
        // 或外部收入误归属给第二笔，也不得自动清空第二笔未决。
        writeBalance(balance, 100.0D);
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        List<ClaimJournal.ClaimRecord> remain = storage.pendingClaims();
        assertEquals(1, remain.size(), "未成功的第二笔必须保留未决");
        assertEquals(opTwo, remain.get(0).operationId);
        assertEquals("REFUNDING", remain.get(0).state.name());
        assertTrue(manager.isPendingReconciliation(opTwo));
        assertFalse(manager.isPendingReconciliation(opOne), "已成功的第一笔不得留在队列");

        // 按 operationId 区分 provider 回执：第一笔 TRUE，第二笔仍 NULL 时不得结算第二笔。
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return opOne.equals(operationId) ? Boolean.TRUE : null;
            }
        });
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return opTwo.equals(operationId) ? Boolean.TRUE : null;
            }
        });
        assertEquals(1, manager.recoverPendingClaims(), "第二笔收到自己的 TRUE 回执后只补终态");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls, "回执结算不得再次加款");
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(manager.pendingReconciliations().isEmpty());
        storage.close();
    }

    @Test
    void restartRebuildsReconciliationQueueForRefundingWithNaN(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = true;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(plugin.getSearchManager().resolveReconciliation(op, true, "admin"));
        ClaimJournal.ClaimRecord seeded = storage.pendingClaims().get(0);
        assertEquals("REFUNDING", seeded.state.name());
        assertTrue(Double.isNaN(seeded.balanceBeforeRefund));
        storage.close();

        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getMessages().load();
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "NaN 快照 REFUNDING 恢复不得猜余额");
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        List<ClaimJournal.ClaimRecord> queue = manager.pendingReconciliations();
        assertEquals(1, queue.size(), "重启恢复后必须从磁盘重建 REFUNDING 人工对账队列");
        assertEquals(op, queue.get(0).operationId);
        assertEquals("REFUNDING", queue.get(0).state.name(), "队列记录必须是最新 REFUNDING 状态");
        assertTrue(Double.isNaN(queue.get(0).balanceBeforeRefund), "NaN 快照必须原样可见");
        assertTrue(manager.isPendingReconciliation(op));
        assertClaimsListShows(reopened, op, "REFUNDING");

        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return op.equals(operationId) ? Boolean.TRUE : null;
            }
        });
        assertEquals(1, manager.recoverPendingClaims(), "可信回执 TRUE 应只补终态一次");
        assertEquals(0, manager.recoverPendingClaims(), "二次恢复不得重复动作");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "重启恢复加回执结算不得调用 deposit");
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertTrue(manager.pendingReconciliations().isEmpty());
        reopened.getStorage().close();
    }

    @Test
    void restartRebuildsReconciliationQueueForRefundingWithNumericMismatch(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(plugin.getSearchManager().resolveReconciliation(op, true, "admin"));
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        storage.close();

        // 重启前外部交易把余额改为不匹配的 60；恢复必须保留未决并重建队列。
        writeBalance(balance, 60.0D);
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getMessages().load();
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "数值不匹配时不得猜测余额");
        List<ClaimJournal.ClaimRecord> queue = manager.pendingReconciliations();
        assertEquals(1, queue.size());
        assertEquals(op, queue.get(0).operationId);
        assertEquals("REFUNDING", queue.get(0).state.name());
        assertEquals(87.5D, queue.get(0).balanceBeforeRefund, 0.0001D,
                "队列必须携带最新 balanceBeforeRefund 快照");
        assertTrue(manager.isPendingReconciliation(op));
        assertClaimsListShows(reopened, op, "REFUNDING");
        assertEquals(60.0D, readBalance(balance), 0.0001D);

        assertTrue(confirmCredited(manager, op, "auditor"),
                "人工确认已到账只补终态不加款");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "人工确认不调用 deposit");
        assertEquals(60.0D, readBalance(balance), 0.0001D);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(0, manager.recoverPendingClaims());
        assertTrue(manager.pendingReconciliations().isEmpty());
        reopened.getStorage().close();
    }

    @Test
    void restartRebuildsReconciliationQueueWhenVaultMissingDuringRecovery(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(plugin.getSearchManager().resolveReconciliation(op, true, "admin"));
        storage.close();

        clearVault();
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(), "Vault 未就绪时 REFUNDING 不得自动处理");
        assertEquals(1, manager.pendingReconciliations().size(), "Vault 未就绪也必须重建对账队列");
        assertEquals("REFUNDING", manager.pendingReconciliations().get(0).state.name());
        assertTrue(manager.isPendingReconciliation(op));
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "Vault 未就绪恢复不得再次调用 deposit（仅首轮失败调用 1 次）");
        reopened.getStorage().close();
    }

    @Test
    void manualRetryTerminalWriteFailureThenRepeatedConfirmIsRejected(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // 初始退款明确失败 -> REFUNDING。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 第一次人工确认未退款：重试 deposit 成功一次，但 REFUNDED 终态写入失败 -> 返回 false。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        replaceJournal(storage, dir, "REFUNDED");
        assertFalse(confirmNotCredited(manager, op, "auditor"),
                "REFUNDED 终态写入失败时不得报告结算成功");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "初始失败 + 人工重试各调用一次 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);

        // 第二次同命令：人工重试已持久化消费，必须拒绝且绝不能再次 deposit。
        boolean second = confirmNotCredited(manager, op, "auditor");
        assertFalse(second, "重复 confirm-not-credited 必须拒绝: depositCalls="
                + PaymentRecoveryAtomicityTest.FakeVault.depositCalls
                + " depositSuccesses=" + PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses
                + " balance=" + readBalance(balance));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "重复人工确认不得新增 depositCalls");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses,
                "重复人工确认不得新增入账");
        assertEquals(100.0D, readBalance(balance), 0.0001D, "余额只能退一次到 100");
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size(), "终态写失败后必须保留未决记录");
        assertEquals("REFUND_RETRY_UNKNOWN", pending.get(0).state.name(),
                "入账成功但 REFUNDED 终态写失败必须 fsync 记录 REFUND_RETRY_UNKNOWN（不再保持无结果类别）");
        assertEquals(2, pending.get(0).refundAttempt, "结果状态必须保留已消费的 attempt=2 代次");
        assertTrue(manager.isPendingReconciliation(op), "REFUND_RETRY_UNKNOWN 必须保留在人工对账队列");

        // 已到账只能由 confirm-credited 补终态，绝不再调用 deposit。
        assertTrue(confirmCredited(manager, op, "auditor"),
                "显式确认已到账必须能够为 REFUND_RETRYING 补写 REFUNDED 终态");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "confirm-credited 不得再次调用 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty(), "补终态后不得残留未决记录");
        assertFalse(confirmNotCredited(manager, op, "late-auditor"), "终态后不得再次确认重试");
        assertFalse(confirmCredited(manager, op, "late-auditor"), "终态后不得重复补终态");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void manualRetryUnknownResultThenRepeatedConfirmAndRestartNeverDepositAgain(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        // 初始退款明确失败 -> REFUNDING。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        // 第一次人工确认未退款：deposit 实际入账后抛异常（结果未知），只能返回 false。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 3;
        assertFalse(confirmNotCredited(manager, op, "auditor"),
                "入账后抛异常属于结果未知，不得报告结算成功");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses, "只允许实际入账一次");
        assertEquals(100.0D, readBalance(balance), 0.0001D);

        // 第二次同命令必须拒绝，不得二次入账。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        boolean second = confirmNotCredited(manager, op, "auditor");
        assertFalse(second, "结果未知后重复 confirm-not-credited 必须拒绝: depositCalls="
                + PaymentRecoveryAtomicityTest.FakeVault.depositCalls
                + " depositSuccesses=" + PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses
                + " balance=" + readBalance(balance));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals("REFUND_RETRY_UNKNOWN", pending.get(0).state.name(),
                "入账后抛异常（UNKNOWN）必须 fsync 记录结果类别 REFUND_RETRY_UNKNOWN");
        assertEquals(2, pending.get(0).refundAttempt, "未知结果必须保留 attempt=2 代次");
        storage.close();

        // 关闭重开：恢复必须识别 REFUND_RETRY_UNKNOWN 已消费，不得再次 deposit。
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getMessages().load();
        SearchManager recoveredManager = reopened.getSearchManager();
        assertEquals(0, recoveredManager.recoverPendingClaims(),
                "REFUND_RETRY_UNKNOWN 无 provider 回执恢复必须 fail-closed");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "重启恢复不得对已消费人工重试的记录再次 deposit");
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertEquals("REFUND_RETRY_UNKNOWN", reopened.getStorage().pendingClaims().get(0).state.name());
        assertEquals(2, reopened.getStorage().pendingClaims().get(0).refundAttempt);
        assertTrue(recoveredManager.isPendingReconciliation(op),
                "重启后 REFUND_RETRY_UNKNOWN 必须重建到人工对账队列");
        assertFalse(confirmNotCredited(recoveredManager, op, "auditor-after-restart"),
                "重启后重复 confirm-not-credited 仍必须拒绝");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertEquals(0, recoveredManager.recoverPendingClaims(), "二次恢复保持幂等");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);

        // 只有 confirm-credited 可补终态，且绝不再次加款。
        assertTrue(confirmCredited(recoveredManager, op, "auditor-after-restart"),
                "重启后 confirm-credited 只能补终态");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertEquals(0, recoveredManager.recoverPendingClaims());
        reopened.getStorage().close();
    }

    @Test
    void manualRetryTransitionPersistenceFailureNeverCallsDeposit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);

        // 注入 REFUND_RETRYING 消费状态落盘失败：模拟转换落盘前崩溃/磁盘故障，绝不能调用 deposit。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        replaceJournal(storage, dir, "REFUND_RETRYING");
        assertFalse(confirmNotCredited(manager, op, "auditor"),
                "REFUND_RETRYING 消费状态落盘失败时不得报告重试成功");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "转换未落盘前绝不能调用 Vault.deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D, "转换未落盘绝不能改动余额");
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals("REFUNDING", pending.get(0).state.name(),
                "消费状态写入失败必须保持原 REFUNDING（未消费重试权）");
        assertTrue(manager.isPendingReconciliation(op));

        // 磁盘恢复后再次人工确认：转换才能落盘并执行唯一一次重试 deposit。
        assertTrue(confirmNotCredited(manager, op, "auditor"),
                "转换落盘成功后应完成唯一一次重试并写终态");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }

    @Test
    void manualRetryConsumedStateSurvivesCrashBeforeDepositAndRecoveryIsIdempotent(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);

        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        // 模拟唯一一次人工重试权已原子落盘、但调用 deposit 前进程崩溃。
        assertTrue(storage.markClaimRefundRetryingNow(op), "REFUNDING→REFUND_RETRYING 必须原子持久化");
        assertEquals("REFUND_RETRYING", storage.pendingClaims().get(0).state.name());
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();

        installVault(balance);
        XrSearchContext firstRestart = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager firstManager = firstRestart.getSearchManager();
        assertEquals(0, firstManager.recoverPendingClaims(),
                "转向 REFUND_RETRYING 后崩溃：恢复不得再次调用 deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, firstRestart.getStorage().pendingClaims().size());
        assertEquals("REFUND_RETRYING", firstRestart.getStorage().pendingClaims().get(0).state.name());
        assertTrue(firstManager.isPendingReconciliation(op), "重启必须重建 REFUND_RETRYING 对账队列");
        assertFalse(confirmNotCredited(firstManager, op, "auditor-after-crash"),
                "重启后重复 confirm-not-credited 仍必须拒绝");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, firstManager.recoverPendingClaims(), "同一进程二次恢复幂等");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        firstRestart.getStorage().close();

        installVault(balance);
        XrSearchContext secondRestart = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        assertEquals(0, secondRestart.getSearchManager().recoverPendingClaims(),
                "再次重启仍不得对已消费 REFUND_RETRYING 调用 deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals("REFUND_RETRYING", secondRestart.getStorage().pendingClaims().get(0).state.name());
        assertEquals(87.5D, readBalance(balance), 0.0001D, "未真正发起重试时余额不得变化");
        assertTrue(secondRestart.getSearchManager().isPendingReconciliation(op));
        secondRestart.getStorage().close();
    }

    // ------------------------------------------------------------------
    // 测试辅助（与 PaymentRecoveryAtomicityTest 相同语义，保持两个测试类彼此独立）
    // ------------------------------------------------------------------

    private static void installVault(Path balanceFile) throws Exception {
        PaymentRecoveryAtomicityTest.FakeVault.balanceFile = balanceFile;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawOk = true;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawThrowsAfterDebit = false;
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawCalls = 0;
        PaymentRecoveryAtomicityTest.FakeVault.depositCalls = 0;
        PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses = 0;
        Method getBalance = PaymentRecoveryAtomicityTest.FakeVault.class.getMethod(
                "getBalance", OfflinePlayer.class);
        Method has = PaymentRecoveryAtomicityTest.FakeVault.class.getMethod(
                "has", OfflinePlayer.class, double.class);
        Method withdraw = PaymentRecoveryAtomicityTest.FakeVault.class.getMethod(
                "withdrawPlayer", OfflinePlayer.class, double.class);
        Method deposit = PaymentRecoveryAtomicityTest.FakeVault.class.getMethod(
                "depositPlayer", OfflinePlayer.class, double.class);
        Method success = PaymentRecoveryAtomicityTest.Response.class.getMethod("transactionSuccess");
        setStatic("economy", new PaymentRecoveryAtomicityTest.FakeVault());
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

    /** 通过反射调用人工核对入口：修复前方法不存在时稳定失败，修复后真实执行同一路径。 */
    private static boolean confirmCredited(SearchManager manager, String op, String actor) {
        return invokeManual(manager, "confirmRefundCredited", op, actor);
    }

    private static boolean confirmNotCredited(SearchManager manager, String op, String actor) {
        return invokeManual(manager, "confirmRefundNotCreditedAndRetry", op, actor);
    }

    private static boolean invokeManual(SearchManager manager, String methodName, String op, String actor) {
        try {
            Method method = manager.getClass().getMethod(methodName, String.class, String.class);
            return Boolean.TRUE.equals(method.invoke(manager, op, actor));
        } catch (NoSuchMethodException missing) {
            throw new AssertionError("缺少可审计人工核对入口: " + methodName);
        } catch (java.lang.reflect.InvocationTargetException target) {
            Throwable cause = target.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new AssertionError(cause);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static boolean manualAuditContains(Path dir, String op, String decision, String actor)
            throws Exception {
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        if (!Files.isRegularFile(audit)) {
            return false;
        }
        String content = new String(Files.readAllBytes(audit), StandardCharsets.UTF_8);
        return content.contains("op=" + op) && content.contains("decision=" + decision)
                && content.contains("actor=" + actor);
    }

    private static void assertClaimsListShows(XrSearchContext plugin, String op, String state) {
        org.bukkit.entity.Player admin = FakeBukkit.createPlayer("ClaimsAdmin", "world");
        FakeBukkit.state(admin).grantedPermissions.add("xrsearch.admin");
        FakeBukkit.state(admin).messages.clear();
        new com.xrsearch.command.XrCommand(plugin)
                .onCommand(admin, null, "xrs", new String[]{"claims", "list"});
        String all = org.bukkit.ChatColor.stripColor(
                String.join("\n", FakeBukkit.state(admin).messages));
        assertTrue(all.contains(op), "/xrs claims list 必须展示重启后的未决 op: " + all);
        assertTrue(all.contains(state), "/xrs claims list 必须展示最新状态 " + state + ": " + all);
    }

    private static double readBalance(Path file) throws Exception {
        return Double.parseDouble(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    /** 注入 REFUNDED 终态写失败（模拟 WAL 在资金动作之后落盘失败）。 */
    private static ClaimJournal replaceJournal(Storage storage, Path dataDir, final String failState)
            throws Exception {
        Field field = YamlStorage.class.getDeclaredField("claimJournal");
        field.setAccessible(true);
        ClaimJournal old = (ClaimJournal) field.get(storage);
        if (old != null) {
            old.close();
        }
        File file = dataDir.resolve("claims.journal").toFile();
        Constructor<ClaimJournal> ctor = ClaimJournal.class.getDeclaredConstructor(
                File.class, Logger.class, Consumer.class);
        ctor.setAccessible(true);
        // 只对目标状态注入“一次”写盘失败，模拟可恢复的瞬时磁盘故障；重试时 WAL 已恢复可用。
        final java.util.concurrent.atomic.AtomicBoolean fired =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        Consumer<String> hook = new Consumer<String>() {
            @Override
            public void accept(String operation) {
                if (operation != null && operation.contains(failState)
                        && fired.compareAndSet(false, true)) {
                    throw new IllegalStateException("injected WAL failure: " + operation);
                }
            }
        };
        ClaimJournal journal = ctor.newInstance(file, null, hook);
        field.set(storage, journal);
        return journal;
    }
}