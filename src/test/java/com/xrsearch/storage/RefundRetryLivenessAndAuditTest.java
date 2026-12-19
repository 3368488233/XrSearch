package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.ManualReconciliationResult;
import com.xrsearch.search.SearchManager;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * r10：P1-01 人工重试消费后可达性（明确失败/未知/转换后崩溃）与 P2-01 confirm-credited
 * 对 provider 明确 FALSE 的对称拒绝；P3-01 审计短写与终态补写注入测试亦在本类。
 */
class RefundRetryLivenessAndAuditTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000001010");
    private static final String POINT_KEY = "world:23:64:23";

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
    void explicitRetryFailureThenNewAuthorizationSettlesExactlyOnce(@TempDir Path dir) throws Exception {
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

        // 第一次人工重试也明确失败：旧实现在此永久停在 REFUND_RETRYING，没有任何合法路径继续退款。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(confirmNotCredited(manager, op, "auditor-1"),
                "明确失败的重试不得报告结算成功");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        ClaimJournal.ClaimRecord failed = storage.pendingClaims().get(0);
        assertEquals("REFUND_RETRY_FAILED", failed.state.name(),
                "明确 DEPOSIT_FAILED 必须先 fsync 记录为 REFUND_RETRY_FAILED，才能提供新的显式授权路径");
        assertEquals(2, refundAttempt(failed), "第一次人工重试应为 attempt=2");

        // Vault 恢复且 provider 权威回执明确 FALSE：新的显式授权只再尝试一次并成功结算。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.FALSE;
            }
        });
        ManualReconciliationResult healed =
                manager.confirmRefundNotCreditedAndRetryResult(op, "auditor-2");
        if (healed != ManualReconciliationResult.SETTLED) {
            List<ClaimJournal.ClaimRecord> leftAfterHeal = storage.pendingClaims();
            String stateText = leftAfterHeal.isEmpty() ? "empty" : leftAfterHeal.get(0).state.name();
            assertEquals(ManualReconciliationResult.SETTLED, healed,
                    "明确失败后经新的显式授权必须能完成退款，而不是永久悬挂: state="
                            + stateText + " calls="
                            + PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        }
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "初始失败 + 第一次失败 + 新授权成功各调用一次 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses,
                "每笔 operation 最多真实入账一次");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty(), "终态后不得残留未决");

        // 重复同一新授权（已终态）绝不再调用 deposit。
        assertFalse(confirmNotCredited(manager, op, "auditor-2-repeat"),
                "重复授权必须拒绝");
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(manualAuditContains(dir, op, "confirm-not-credited", "auditor-2"),
                "新授权必须写入带 attempt 的审计记录");
        assertTrue(manualAuditContains(dir, op, "attempt=3"),
                "审计必须可追溯新的 attempt 编号");
        storage.close();
    }

    @Test
    void crashBeforeDepositAfterRetryAuthorizationWithProviderFalseAllowsNewAuthorization(@TempDir Path dir)
            throws Exception {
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
        // 模拟 REFUND_RETRYING(attempt=2) 已落盘、调用 deposit 前进程崩溃。
        assertTrue(storage.markClaimRefundRetryingNow(op));
        ClaimJournal.ClaimRecord crashed = storage.pendingClaims().get(0);
        assertEquals("REFUND_RETRYING", crashed.state.name());
        assertEquals(2, refundAttempt(crashed));
        storage.close();

        // 重启且 provider 权威回执 FALSE：恢复不得自动退款，但必须提供安全的新显式授权路径。
        installVault(balance);
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.FALSE;
            }
        });
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager recovered = reopened.getSearchManager();
        assertEquals(0, recovered.recoverPendingClaims(),
                "转换后调用前崩溃恢复不得自动/盲目调用 deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, reopened.getStorage().pendingClaims().size());
        assertEquals("REFUND_RETRYING", reopened.getStorage().pendingClaims().get(0).state.name());
        assertEquals(87.5D, readBalance(balance), 0.0001D);

        ManualReconciliationResult result =
                recovered.confirmRefundNotCreditedAndRetryResult(op, "auditor-after-crash");
        assertEquals(ManualReconciliationResult.SETTLED, result,
                "provider 明确 FALSE 时必须允许新的显式授权完成退款");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(reopened.getStorage().pendingClaims().isEmpty());
        assertFalse(confirmNotCredited(recovered, op, "auditor-repeat"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, recovered.recoverPendingClaims());
        reopened.getStorage().close();
    }

    @Test
    void unknownAttemptWithProviderFalseAllowsNewAuthorizationButNullStillRejects(@TempDir Path dir)
            throws Exception {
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
        // 第一次人工重试抛异常（未入账，结果未知），记录为 REFUND_RETRY_UNKNOWN(attempt=2)。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 2;
        assertFalse(confirmNotCredited(manager, op, "auditor-unknown"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        ClaimJournal.ClaimRecord unknown = storage.pendingClaims().get(0);
        assertEquals("REFUND_RETRY_UNKNOWN", unknown.state.name());
        assertEquals(2, refundAttempt(unknown));

        // provider 无结论（null）时，重复提交原“未退款”声明仍必须拒绝且绝不再次 deposit。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertFalse(confirmNotCredited(manager, op, "auditor-null"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D);

        // provider 权威回执明确 FALSE（该次 operation 未入账）才可走新的显式授权。
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.FALSE;
            }
        });
        ManualReconciliationResult result =
                manager.confirmRefundNotCreditedAndRetryResult(op, "auditor-false-retry");
        assertEquals(ManualReconciliationResult.SETTLED, result,
                "provider FALSE 明确未入账后应允许新的显式授权完成退款");
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses,
                "provider 明确 FALSE 证明前次未入账，新授权只成功入账一次");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertFalse(confirmNotCredited(manager, op, "auditor-repeat"));
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void confirmCreditedRejectsProviderFalseWithoutMutatingWalOrBalance(@TempDir Path dir) throws Exception {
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
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());

        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.FALSE;
            }
        });
        Path journal = dir.resolve("claims.journal");
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        String walBefore = sha256(Files.readAllBytes(journal));
        boolean auditExisted = Files.exists(audit);
        byte[] auditBefore = auditExisted ? Files.readAllBytes(audit) : new byte[0];

        ManualReconciliationResult result =
                manager.confirmRefundCreditedResult(op, "auditor-false");
        assertEquals(ManualReconciliationResult.REJECTED, result,
                "provider 明确 FALSE 时普通 confirm-credited 必须拒绝，不得写 REFUNDED 终态");
        assertEquals(walBefore, sha256(Files.readAllBytes(journal)),
                "provider FALSE 拒绝路径不得改动 WAL 文件（含追加/压缩/重写）");
        assertEquals(87.5D, readBalance(balance), 0.0001D, "余额不得变化");
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name(),
                "记录必须保持 REFUNDING 未决，退款义务仍可恢复");
        assertEquals(auditExisted, Files.exists(audit),
                "provider FALSE 拒绝路径不应静默写成功审计");
        if (auditExisted) {
            assertArrayEquals(auditBefore, Files.readAllBytes(audit));
        }
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "confirm-credited 永远不得调用 deposit");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        storage.close();
    }

    @Test
    void confirmCreditedProviderTrueOnlyFinalizesWithoutDeposit(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.TRUE;
            }
        });
        assertEquals(ManualReconciliationResult.SETTLED,
                manager.confirmRefundCreditedResult(op, "auditor-true"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "provider TRUE 只补终态不调用 deposit");
        assertEquals(87.5D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertEquals(ManualReconciliationResult.REJECTED,
                manager.confirmRefundCreditedResult(op, "auditor-true-repeat"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void independentManualCheckUnlocksRetryUnknownThenNewAuthorizationSettlesOnce(@TempDir Path dir)
            throws Exception {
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
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 2;
        assertFalse(confirmNotCredited(manager, op, "auditor-unknown"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals("REFUND_RETRY_UNKNOWN", storage.pendingClaims().get(0).state.name());
        assertEquals(2, refundAttempt(storage.pendingClaims().get(0)));

        // 无 provider 回执时重复原声明被拒绝。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertFalse(confirmNotCredited(manager, op, "auditor-repeat"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);

        // 独立人工核对必须有理由；provider TRUE 时拒绝核对为未入账。
        assertEquals(ManualReconciliationResult.REJECTED,
                manager.confirmRefundAttemptFailedResult(op, "auditor", "   "));
        VaultHook.setRefundVerifier(new VaultHook.RefundVerifier() {
            @Override
            public Boolean refunded(String operationId) {
                return Boolean.TRUE;
            }
        });
        assertEquals(ManualReconciliationResult.REJECTED,
                manager.confirmRefundAttemptFailedResult(op, "auditor", "provider 已回执到账"));
        assertEquals("REFUND_RETRY_UNKNOWN", storage.pendingClaims().get(0).state.name());
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);

        VaultHook.setRefundVerifier(null);
        assertEquals(ManualReconciliationResult.SETTLED,
                manager.confirmRefundAttemptFailedResult(op, "auditor", "核对 Vault 流水无该笔入账"));
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "confirm-attempt-failed 只落盘人工核对，不调用 deposit");
        ClaimJournal.ClaimRecord failed = storage.pendingClaims().get(0);
        assertEquals("REFUND_RETRY_FAILED", failed.state.name());
        assertEquals(2, refundAttempt(failed));
        assertTrue(manualAuditContains(dir, op, "confirm-attempt-failed",
                "核对 Vault 流水无该笔入账"), "独立人工核对必须写入审计与理由");

        // 明确失败落盘后，新的显式授权最多调用一次 deposit 并成功结算。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        assertEquals(ManualReconciliationResult.SETTLED,
                manager.confirmRefundNotCreditedAndRetryResult(op, "auditor-new-auth"));
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertFalse(confirmNotCredited(manager, op, "auditor-new-auth-repeat"));
        assertEquals(3, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        storage.close();
    }

    @Test
    void auditShortWritesStillProduceWholeLinesWithoutDuplicates(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;

        ManualAuditLog.setTestWriteInterceptor(new ManualAuditLog.WriteInterceptor() {
            @Override
            public int write(Path path, FileChannel channel, ByteBuffer buffer) throws IOException {
                int limit = buffer.limit();
                int chunk = Math.min(7, buffer.remaining());
                buffer.limit(buffer.position() + chunk);
                try {
                    return channel.write(buffer);
                } finally {
                    buffer.limit(limit);
                }
            }
        });
        try {
            assertEquals(ManualReconciliationResult.SETTLED,
                    manager.confirmRefundNotCreditedAndRetryResult(op, "auditor-short-write"));
        } finally {
            ManualAuditLog.clearTestWriteInterceptor();
        }

        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        Path audit = dir.resolve(ManualAuditLog.FILE_NAME);
        String content = new String(Files.readAllBytes(audit), StandardCharsets.UTF_8);
        assertTrue(content.endsWith("\n"), "短写循环完成后审计文件必须以换行结尾");
        assertFalse(content.contains("\n\n"), "不得出现空行或半行残留");
        String[] lines = content.split("\n");
        assertEquals(2, lines.length, "一次人工决定只能有一条 start 与一条 outcome");
        String startId = null;
        int starts = 0;
        int outcomes = 0;
        for (String line : lines) {
            assertTrue(line.contains("\tid="), "审计行必须包含固定审计 ID: " + line);
            assertTrue(line.contains("\tkey="), "审计行必须包含幂等追加键: " + line);
            for (String field : new String[]{"\top=", "\tactor=", "\tdecision=", "\tattempt=",
                    "\tphase=", "\toutcome=", "\tdetail="}) {
                assertTrue(line.contains(field), "审计行字段完整不得截断(" + field + "): " + line);
            }
            String id = line.split("\tid=")[1].split("\t")[0];
            if (line.contains("\tphase=start\t")) {
                starts++;
                startId = id;
                assertTrue(line.contains("\tkey=" + id + "#start"), "start 幂等键必须由固定审计 ID 派生");
            } else if (line.contains("\tphase=outcome\t")) {
                outcomes++;
                assertEquals(startId, id, "同一人工决定的 start/outcome 必须共用固定审计 ID");
                assertTrue(line.contains("\tkey=" + id + "#outcome"), "outcome 幂等键必须由固定审计 ID 派生");
            }
        }
        assertEquals(1, starts);
        assertEquals(1, outcomes);
        assertFalse(Files.exists(dir.resolve(ManualAuditLog.FILE_NAME + ".pending")),
                "正常路径不得遗留 pending outcome");
        assertEquals(0, manager.recoverPendingClaims(), "WAL 已终态二次恢复幂等");
        assertEquals(content, new String(Files.readAllBytes(audit), StandardCharsets.UTF_8),
                "正常路径恢复不得追加重复审计行");
        storage.close();
    }

    @Test
    void outcomeWriteFailureRollsBackPartialLineAndRestartFlushesIdempotently(@TempDir Path dir)
            throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedWithdrawing(storage, 100.0D, 12.5D);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "admin"));
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;

        final int[] mainWrites = {0};
        ManualAuditLog.setTestWriteInterceptor(new ManualAuditLog.WriteInterceptor() {
            @Override
            public int write(Path path, FileChannel channel, ByteBuffer buffer) throws IOException {
                if (path.getFileName().toString().equals(ManualAuditLog.FILE_NAME)) {
                    mainWrites[0]++;
                    if (mainWrites[0] == 2) {
                        int partial = Math.min(11, buffer.remaining());
                        ByteBuffer chunk = buffer.duplicate();
                        chunk.limit(chunk.position() + partial);
                        channel.write(chunk);
                        buffer.position(buffer.position() + partial);
                        throw new IOException("injected outcome main write failure");
                    }
                }
                return channel.write(buffer);
            }
        });
        ManualReconciliationResult duringFailure;
        try {
            duringFailure = manager.confirmRefundNotCreditedAndRetryResult(op, "auditor-outcome-fail");
        } finally {
            ManualAuditLog.clearTestWriteInterceptor();
        }
        assertEquals(ManualReconciliationResult.UNKNOWN, duringFailure,
                "终态已结算但 outcome 审计写失败必须明确报告 UNKNOWN，不得伪报 SETTLED");
        assertEquals(2, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty(), "WAL 资金终态已结算一次，不得回滚重试");
        Path audit = dir.resolve(ManualAuditLog.FILE_NAME);
        String beforeRestart = new String(Files.readAllBytes(audit), StandardCharsets.UTF_8);
        assertTrue(beforeRestart.endsWith("\n"), "部分 outcome 必须被截断回滚，不得留半行");
        assertEquals(1, beforeRestart.split("\n").length, "失败回滚后主审计只保留完整 start 行");
        assertTrue(beforeRestart.contains("\tphase=start\t"));
        Path pending = dir.resolve(ManualAuditLog.FILE_NAME + ".pending");
        assertTrue(Files.isRegularFile(pending), "outcome 主日志写失败必须保留 pending 待重启补写");
        assertFalse(new String(Files.readAllBytes(pending), StandardCharsets.UTF_8).isEmpty());
        storage.close();

        // 模拟重启：WAL 为空，recover 仍必须先幂等补写 pending outcome。
        installVault(balance);
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager recovered = reopened.getSearchManager();
        assertEquals(0, recovered.recoverPendingClaims(), "WAL 已终态，恢复只补审计不得产生经济动作");
        String afterRestart = new String(Files.readAllBytes(audit), StandardCharsets.UTF_8);
        String[] lines = afterRestart.split("\n");
        assertEquals(2, lines.length, "重启补写后主审计应有完整 start/outcome 两行");
        assertTrue(lines[0].contains("\tphase=start\t"));
        assertTrue(lines[1].contains("\tphase=outcome\t"));
        assertTrue(lines[1].contains("\toutcome=refunded-terminal"));
        String idStart = lines[0].split("\tid=")[1].split("\t")[0];
        String idOutcome = lines[1].split("\tid=")[1].split("\t")[0];
        assertEquals(idStart, idOutcome, "重启补写必须以固定审计 ID 幂等关联同一人工决定");
        assertFalse(Files.exists(pending), "补写成功后必须清理 pending");
        assertEquals(0, recovered.recoverPendingClaims(), "二次恢复必须幂等");
        assertEquals(afterRestart, new String(Files.readAllBytes(audit), StandardCharsets.UTF_8),
                "二次恢复不得追加重复审计行");
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "重启补审计不得再次调用 deposit");
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        reopened.getStorage().close();
    }

    private static String seedWithdrawing(Storage storage, double balanceBefore, double cost) {
        String op = "r10-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, OWNER, POINT_KEY, System.currentTimeMillis(), cost));
        assertTrue(storage.markClaimWithdrawingNow(op, balanceBefore));
        return op;
    }

    private static ManualReconciliationResult confirmNotCreditedResult(
            SearchManager manager, String op, String actor) {
        try {
            Method method = manager.getClass().getMethod(
                    "confirmRefundNotCreditedAndRetryResult", String.class, String.class);
            return (ManualReconciliationResult) method.invoke(manager, op, actor);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static boolean confirmNotCredited(SearchManager manager, String op, String actor) {
        return confirmNotCreditedResult(manager, op, actor) == ManualReconciliationResult.SETTLED;
    }

    private static boolean manualAuditContains(Path dir, String op, String... needles) throws Exception {
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        if (!Files.exists(audit)) {
            return false;
        }
        String content = new String(Files.readAllBytes(audit), StandardCharsets.UTF_8);
        if (!content.contains("op=" + op)) {
            return false;
        }
        for (String needle : needles) {
            if (!content.contains(needle)) {
                return false;
            }
        }
        return true;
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

    private static double readBalance(Path file) throws Exception {
        return Double.parseDouble(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    private static int refundAttempt(ClaimJournal.ClaimRecord record) {
        try {
            Field field = ClaimJournal.ClaimRecord.class.getField("refundAttempt");
            return ((Integer) field.get(record)).intValue();
        } catch (Throwable missingOrOld) {
            return -1;
        }
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(data);
        StringBuilder builder = new StringBuilder();
        for (byte b : hash) {
            builder.append(String.format("%02x", b));
        }
        return builder.toString();
    }
}
