package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.SearchManager;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-01（r9）：WITHDRAWING 无 provider 按 operationId 回执时，共享余额恰好回到扣费前
 * 也不能作为“未扣费”证据——外部入账可能正好掩盖真实扣费；恢复必须 fail-closed 保留
 * WITHDRAWING 并入人工队列，只有管理员确认已扣费后才退款一次。
 */
class WithdrawingMaskedByExternalIncomeTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000321");
    private static final String POINT_KEY = "world:21:64:21";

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

    @Test
    void withdrawingMaskedByExternalIncomeStaysPendingUntilAdminRefund(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 100.0D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        String op = "masked-withdrawing-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        assertTrue(storage.beginClaimNow(op, OWNER, POINT_KEY, now, 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D),
                "WAL 必须持久化 WITHDRAWING 与扣费前余额快照");

        // 真实扣费 12.5：100 -> 87.5；随后一笔外部收入恰好 12.5，把共享余额补回扣费前 100。
        Player player = FakeBukkit.createPlayer("MaskedPlayer", "world");
        assertTrue(VaultHook.withdraw(player, 12.5D), "模拟真实 Vault 扣费应成功");
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        writeBalance(balance, 100.0D);
        storage.close();

        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = reopened.getSearchManager();
        assertEquals(0, manager.recoverPendingClaims(),
                "无 provider 回执时不得因余额等于扣费前快照而自动回滚");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "自动恢复不得调用 deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D, "恢复不得改动共享余额");
        List<ClaimJournal.ClaimRecord> pending = reopened.getStorage().pendingClaims();
        assertEquals(1, pending.size(), "WITHDRAWING 不得被清空或自动 ROLLED_BACK");
        assertEquals(ClaimJournal.State.WITHDRAWING, pending.get(0).state,
                "必须保持 WITHDRAWING 未决状态等待人工核对");
        assertEquals(op, pending.get(0).operationId);
        assertEquals(100.0D, pending.get(0).balanceBefore, 0.0001D);
        assertTrue(manager.isPendingReconciliation(op), "WITHDRAWING 必须进入人工对账队列");
        assertEquals(1, manager.pendingReconciliations().size());
        assertEquals(0, manager.recoverPendingClaims(), "二次恢复保持未决");
        assertTrue(manager.isPendingReconciliation(op));

        // 无回执只能人工核对；管理员确认已扣费后退款一次，外部收入不被吞掉：100 + 12.5 = 112.5。
        assertTrue(manager.resolveReconciliation(op, true, "test-admin"),
                "管理员确认已扣费后应退款一次并写终态");
        assertEquals(112.5D, readBalance(balance), 0.0001D,
                "只退本次扣费 12.5，外部收入 12.5 必须保留");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertFalse(manager.resolveReconciliation(op, true, "late-admin"));
        assertEquals(0, manager.recoverPendingClaims());
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "二次操作不得重复退款");
        reopened.getStorage().close();
    }

    private static void installVault(Path balanceFile) throws Exception {
        PaymentRecoveryAtomicityTest.FakeVault.balanceFile = balanceFile;
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawOk = true;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawThrowsAfterDebit = false;
        PaymentRecoveryAtomicityTest.FakeVault.balanceThrows = false;
        PaymentRecoveryAtomicityTest.FakeVault.withdrawCalls = 0;
        PaymentRecoveryAtomicityTest.FakeVault.depositCalls = 0;
        PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses = 0;
        Class<PaymentRecoveryAtomicityTest.FakeVault> fake = PaymentRecoveryAtomicityTest.FakeVault.class;
        setStatic("economy", new PaymentRecoveryAtomicityTest.FakeVault());
        setStatic("getBalance", fake.getMethod("getBalance", OfflinePlayer.class));
        setStatic("has", fake.getMethod("has", OfflinePlayer.class, double.class));
        setStatic("withdraw", fake.getMethod("withdrawPlayer", OfflinePlayer.class, double.class));
        setStatic("deposit", fake.getMethod("depositPlayer", OfflinePlayer.class, double.class));
        setStatic("success", PaymentRecoveryAtomicityTest.Response.class.getMethod("transactionSuccess"));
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
}
