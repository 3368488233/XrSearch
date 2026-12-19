package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.ManualReconciliationResult;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.OfflinePlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-01（r9）：人工确认公共入口必须在最开头拒绝服务器主线程/区域线程，
 * 不得发生审计 FileChannel/force、不得调用 Vault、不得修改余额或 WAL。
 */
class ManualReconciliationThreadGuardTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-000000000654");
    private static final String POINT_KEY = "world:22:64:22";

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
    void serverThreadConfirmCreditedRejectedBeforeAuditVaultOrWalIo(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage realStorage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedRefunding(realStorage, manager);
        List<ClaimJournal.ClaimRecord> snapshot = realStorage.pendingClaims();
        assertEquals(1, snapshot.size());
        assertEquals("REFUNDING", snapshot.get(0).state.name());
        installServerThreadStorage(manager, realStorage, snapshot);

        Path journal = dir.resolve("claims.journal");
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        byte[] walBefore = Files.readAllBytes(journal);
        assertFalse(Files.exists(audit), "初始场景不应有人工审计文件");
        int callsBefore = PaymentRecoveryAtomicityTest.FakeVault.depositCalls;
        int successesBefore = PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses;

        Boolean previous = ServerThreads.markServerThread(true);
        boolean result;
        try {
            result = manager.confirmRefundCredited(op, "server-thread-caller");
        } finally {
            ServerThreads.restore(previous);
        }

        assertFalse(result, "服务器线程调用 confirm-credited 必须立即拒绝");
        assertEquals(callsBefore, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "服务器线程拒绝路径不得调用 Vault.deposit");
        assertEquals(successesBefore, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D, "余额不得变化");
        assertFalse(Files.exists(audit), "服务器线程拒绝路径不得创建/写入审计文件（无 FileChannel/force）");
        assertArrayEquals(walBefore, Files.readAllBytes(journal),
                "服务器线程拒绝路径不得追加/修改 WAL");
        List<ClaimJournal.ClaimRecord> pending = realStorage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals("REFUNDING", pending.get(0).state.name(), "记录必须保持原 REFUNDING 状态");
        realStorage.close();
    }

    @Test
    void serverThreadConfirmNotCreditedRejectedBeforeAuditVaultOrWalIo(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage realStorage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedRefunding(realStorage, manager);
        List<ClaimJournal.ClaimRecord> snapshot = realStorage.pendingClaims();
        assertEquals(1, snapshot.size());
        assertEquals("REFUNDING", snapshot.get(0).state.name());
        installServerThreadStorage(manager, realStorage, snapshot);

        Path journal = dir.resolve("claims.journal");
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        byte[] walBefore = Files.readAllBytes(journal);
        assertFalse(Files.exists(audit), "初始场景不应有人工审计文件");
        int callsBefore = PaymentRecoveryAtomicityTest.FakeVault.depositCalls;
        int successesBefore = PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses;

        Boolean previous = ServerThreads.markServerThread(true);
        boolean result;
        try {
            result = manager.confirmRefundNotCreditedAndRetry(op, "server-thread-caller");
        } finally {
            ServerThreads.restore(previous);
        }

        assertFalse(result, "服务器线程调用 confirm-not-credited 必须立即拒绝");
        assertEquals(callsBefore, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "服务器线程拒绝路径不得调用 Vault.deposit");
        assertEquals(successesBefore, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(87.5D, readBalance(balance), 0.0001D, "余额不得变化");
        assertFalse(Files.exists(audit), "服务器线程拒绝路径不得创建/写入审计文件（无 FileChannel/force）");
        assertArrayEquals(walBefore, Files.readAllBytes(journal),
                "服务器线程拒绝路径不得追加/修改 WAL（无 REFUND_RETRYING 写入）");
        List<ClaimJournal.ClaimRecord> pending = realStorage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals("REFUNDING", pending.get(0).state.name(), "记录必须保持原 REFUNDING 状态");
        realStorage.close();
    }

    @Test
    void asyncConfirmNotCreditedRunsOffServerThreadAndSettlesNormally(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = seedRefunding(storage, manager);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;
        int callsBefore = PaymentRecoveryAtomicityTest.FakeVault.depositCalls;
        Path audit = dir.resolve("claims.journal.manual-audit.log");
        assertFalse(Files.exists(audit));

        final AtomicReference<ManualReconciliationResult> callback =
                new AtomicReference<ManualReconciliationResult>();
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            manager.confirmRefundNotCreditedAndRetryAsync(op, "async-admin",
                    new java.util.function.Consumer<ManualReconciliationResult>() {
                        @Override
                        public void accept(ManualReconciliationResult result) {
                            callback.set(result);
                        }
                    });
        } finally {
            ServerThreads.restore(previous);
        }

        FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
        assertNotNull(async, "异步包装必须投递后台任务而不是在服务器线程同步执行");
        assertNull(callback.get(), "服务器线程调用异步包装不得立即执行经济动作");
        assertEquals(callsBefore, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "异步任务执行前不得调用 Vault.deposit");
        assertFalse(Files.exists(audit), "异步任务执行前不得写审计文件");

        async.run();
        assertEquals(ManualReconciliationResult.SETTLED, callback.get());
        assertEquals(callsBefore + 1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        assertTrue(Files.exists(audit), "异步正常路径应写人工审计");
        storage.close();
    }

    @Test
    void asyncConfirmCreditedRunsOffServerThreadAndOnlyFinalizes(@TempDir Path dir) throws Exception {
        Path balance = dir.resolve("balance.txt");
        writeBalance(balance, 87.5D);
        installVault(balance);
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        SearchManager manager = plugin.getSearchManager();
        String op = "guard-credited-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, OWNER, POINT_KEY, System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D));
        // 初始退款实际入账后抛异常：余额到 100，状态 REFUNDING（结果未知）。
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 3;
        assertFalse(manager.resolveReconciliation(op, true, "seed-admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 0;

        final AtomicReference<ManualReconciliationResult> callback =
                new AtomicReference<ManualReconciliationResult>();
        Boolean previous = ServerThreads.markServerThread(true);
        try {
            manager.confirmRefundCreditedAsync(op, "async-admin",
                    new java.util.function.Consumer<ManualReconciliationResult>() {
                        @Override
                        public void accept(ManualReconciliationResult result) {
                            callback.set(result);
                        }
                    });
        } finally {
            ServerThreads.restore(previous);
        }
        FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
        assertNotNull(async, "异步包装必须投递后台任务");
        assertNull(callback.get(), "异步任务执行前不得立即回调或改 WAL");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(1, storage.pendingClaims().size());

        async.run();
        assertEquals(ManualReconciliationResult.SETTLED, callback.get());
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls,
                "confirm-credited 异步路径只补终态，不得再次 deposit");
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals(100.0D, readBalance(balance), 0.0001D);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }

    private static String seedRefunding(Storage storage, SearchManager manager) {
        String op = "guard-" + UUID.randomUUID();
        assertTrue(storage.beginClaimNow(op, OWNER, POINT_KEY, System.currentTimeMillis(), 12.5D));
        assertTrue(storage.markClaimWithdrawingNow(op, 100.0D));
        PaymentRecoveryAtomicityTest.FakeVault.depositMode = 1;
        assertFalse(manager.resolveReconciliation(op, true, "seed-admin"));
        assertEquals(1, PaymentRecoveryAtomicityTest.FakeVault.depositCalls);
        assertEquals(0, PaymentRecoveryAtomicityTest.FakeVault.depositSuccesses);
        assertEquals("REFUNDING", storage.pendingClaims().get(0).state.name());
        return op;
    }

    /**
     * 模拟第三方/旧自定义 Storage：在服务器线程上 pendingClaims() 仍返回内存快照。
     * 这样 r8 缺少入口线程守卫时会在服务器线程继续执行审计 fsync / Vault.deposit；
     * 修复后入口最开头即拒绝，Storage 方法根本不会被调用。
     */
    private static void installServerThreadStorage(SearchManager manager, final Storage delegate,
                                                   final List<ClaimJournal.ClaimRecord> snapshot) throws Exception {
        final List<ClaimJournal.ClaimRecord> safeSnapshot =
                Collections.unmodifiableList(snapshot);
        Storage proxy = (Storage) Proxy.newProxyInstance(
                Storage.class.getClassLoader(), new Class<?>[]{Storage.class},
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object ignored, Method method, Object[] args) throws Throwable {
                        if ("pendingClaims".equals(method.getName())
                                && (args == null || args.length == 0)) {
                            if (ServerThreads.isServerThread()) {
                                return safeSnapshot;
                            }
                            return invokeDelegate(method, args);
                        }
                        return invokeDelegate(method, args);
                    }

                    private Object invokeDelegate(Method method, Object[] args) throws Throwable {
                        try {
                            return method.invoke(delegate, args);
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause() == null ? failure : failure.getCause();
                        }
                    }
                });
        Class<?> type = manager.getClass();
        Field field = null;
        while (type != null && field == null) {
            try {
                field = type.getDeclaredField("storage");
            } catch (NoSuchFieldException missing) {
                type = type.getSuperclass();
            }
        }
        if (field == null) {
            throw new AssertionError("找不到 SearchManager.storage 字段");
        }
        field.setAccessible(true);
        field.set(manager, proxy);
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
