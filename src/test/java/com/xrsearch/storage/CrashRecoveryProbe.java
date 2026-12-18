package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 真实进程 kill -9 崩溃恢复探针（由 verification/crash-recovery-test.sh 驱动）。
 * <p>
 * P0-02 重点场景：先真实通过 Vault 扣费（WAL 处于 WITHDRAWING，尚未写 PAID），
 * 随后 SIGKILL；恢复阶段分别覆盖 Vault 可用退款一次、Vault 缺失保留未决、
 * 退款返回 false/抛异常保留未决可重试、恢复启动前二次崩溃，以及 AWARDED/COMMITTED 不回归。
 * 所有余额与物品账本都在磁盘文件上，跨 JVM 验证净损失为 0 且不重复退款/发奖。
 */
public final class CrashRecoveryProbe {

    /** 模拟 Vault Economy 提供者；所有状态落盘，跨进程可验证。 */
    public static final class FakeEconomy {
        static volatile Path balanceFile;
        static volatile int depositMode = 0; // 0=成功，1=返回 transactionSuccess=false，2=抛异常
        static volatile int withdrawMode = 0;
        /** 1=getBalance 抛异常（模拟经济插件读余额失败，P1-01 NaN 快照来源）。 */
        static volatile int balanceMode = 0;
        static volatile int depositCalls = 0;
        static volatile int depositSuccesses = 0;

        public double getBalance(OfflinePlayer player) {
            if (balanceMode == 1) {
                throw new IllegalStateException("injected balance read failure");
            }
            try {
                return readBalance(balanceFile);
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }

        public boolean has(OfflinePlayer player, double amount) {
            try {
                return readBalance(balanceFile) + 1.0E-9D >= amount;
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }

        public Response withdrawPlayer(OfflinePlayer player, double amount) {
            try {
                double before = readBalance(balanceFile);
                if (withdrawMode != 0 || before + 1.0E-9D < amount) {
                    return new Response(false);
                }
                double after = before - amount;
                writeBalance(balanceFile, after);
                System.out.println("[probe] 真实扣费 " + player.getUniqueId() + " -" + amount + " -> " + after);
                return new Response(true);
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }

        public Response depositPlayer(OfflinePlayer player, double amount) {
            depositCalls++;
            try {
                if (depositMode == 2) {
                    throw new IllegalStateException("injected deposit exception");
                }
                if (depositMode == 1) {
                    System.out.println("[probe] 模拟退款失败(transactionSuccess=false) " + amount);
                    return new Response(false);
                }
                double after = readBalance(balanceFile) + amount;
                writeBalance(balanceFile, after);
                depositSuccesses++;
                System.out.println("[probe] 离线退款 " + player.getUniqueId() + " +" + amount + " -> " + after);
                return new Response(true);
            } catch (RuntimeException failure) {
                throw failure;
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }
    }

    public static final class Response {
        private final boolean success;

        public Response() {
            this(true);
        }

        Response(boolean success) {
            this.success = success;
        }

        public boolean transactionSuccess() {
            return success;
        }
    }

    private static final UUID OWNER = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String TABLE = "civilian";
    private static final double PRICE = 12.5D;
    private static final double INITIAL = 100.0D;
    private static final double CHARGED = INITIAL - PRICE;

    private CrashRecoveryProbe() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException(
                    "usage: CrashRecoveryProbe <setup|recover> <dir> <stage> [action]");
        }
        String mode = args[0];
        Path dir = Paths.get(args[1]);
        String stage = args[2];
        String action = args.length >= 4 ? args[3] : "normal";
        FakeBukkit.install();
        try {
            if ("setup".equals(mode)) {
                setup(dir, stage);
            } else if ("recover".equals(mode)) {
                recover(dir, stage, action);
            } else {
                throw new IllegalArgumentException("unknown mode " + mode);
            }
        } finally {
            FakeBukkit.uninstall();
        }
        // 正常路径显式退出；setup/hold 已由父进程 SIGKILL 终止。
        System.exit(0);
    }

    private static void setup(Path dir, String stage) throws Exception {
        Files.createDirectories(dir);
        Path balanceFile = dir.resolve("probe-balance.txt");
        Path itemsFile = dir.resolve("probe-items.log");
        writeBalance(balanceFile, INITIAL);
        if (Files.exists(itemsFile)) {
            Files.delete(itemsFile);
        }
        TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 61, 64, 61, Material.CHEST);
        SearchPoint point = manager.link(block, TABLE, "");
        if (point == null) {
            throw new IllegalStateException("link 失败");
        }
        manager.saveNow();
        installVault(balanceFile, 0);

        Storage storage = plugin.getStorage();
        String op = "crash-" + stage + "-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        Player player = FakeBukkit.createPlayer("Probe", "world");
        if (!storage.beginClaimNow(op, OWNER, point.key(), now, PRICE)) {
            throw new IllegalStateException("beginClaimNow 失败");
        }
        double snapshot = INITIAL;
        if ("nan_balance".equals(stage)) {
            // P1-01 复现：经济插件读余额抛异常时，旧实现会把 NaN 快照写进 WITHDRAWING，
            // 崩溃恢复便无法判断是否扣费。探针按旧实现原样落盘这枚 NaN。
            FakeEconomy.balanceMode = 1;
            snapshot = VaultHook.balanceOrNaN(player);
            FakeEconomy.balanceMode = 0;
            if (!Double.isNaN(snapshot)) {
                throw new IllegalStateException("getBalance 抛异常时应得到 NaN 快照: " + snapshot);
            }
        }
        if (!storage.markClaimWithdrawingNow(op, snapshot)) {
            throw new IllegalStateException("markClaimWithdrawingNow(balanceBefore) 失败");
        }
        if ("before_charge".equals(stage) || "nan_balance".equals(stage)) {
            // operationId 经济账本：WITHDRAWING 已落盘，但尚未调用 Vault 扣费即崩溃。
        } else if ("external_tx".equals(stage)) {
            // 尚未扣本次费用，但崩溃窗口内玩家在别的系统花了 30：余额 70 与 100/87.5 都不匹配。
            writeBalance(balanceFile, 70.0D);
        } else {
            // P0-02：走真实 Vault 扣费，余额 100 -> 87.5；随后在写 PAID 前崩溃。
            if (!VaultHook.withdraw(player, PRICE)) {
                throw new IllegalStateException("真实 Vault 扣费失败");
            }
            double afterCharge = readBalance(balanceFile);
            if (Math.abs(afterCharge - CHARGED) > 0.0001D) {
                throw new IllegalStateException("扣费后余额异常: " + afterCharge);
            }
        }
        Files.write(dir.resolve("probe-op.txt"),
                (op + "\n" + point.key() + "\n" + stage).getBytes(StandardCharsets.UTF_8));

        if ("after_reveal".equals(stage) || "after_commit".equals(stage)) {
            if (!storage.markClaimPaidNow(op)) {
                throw new IllegalStateException("markClaimPaidNow 失败");
            }
            if (!storage.markClaimAwardedNow(op)) {
                throw new IllegalStateException("markClaimAwardedNow 失败");
            }
            // 首件奖励已暴露给玩家（每 operation 只追加一次物品账本）。
            Files.write(itemsFile, (op + "\n").getBytes(StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        }
        if ("after_commit".equals(stage)) {
            if (!storage.setLastLoot(OWNER, point.key(), now)) {
                throw new IllegalStateException("setLastLoot 失败");
            }
            if (!storage.commitClaimNow(op, now)) {
                throw new IllegalStateException("commitClaimNow 失败");
            }
            // 落盘 points/loot 与 WAL 后才崩溃，模拟已完整提交后的重启。
            plugin.getSearchManager().saveNow();
            storage.close();
        }
        System.out.println("[probe] READY stage=" + stage + " op=" + op + " point=" + point.key()
                + " wal=" + ("after_charge".equals(stage) || "before_charge".equals(stage)
                || "nan_balance".equals(stage) || "external_tx".equals(stage)
                || "vault_missing".equals(stage) || "refund_fail_return".equals(stage)
                || "refund_fail_throw".equals(stage) || "second_crash".equals(stage)
                || "admin_concurrent".equals(stage) || "refunding_crash".equals(stage)
                ? "WITHDRAWING(no-PAID)" : stage)
                + " balance=" + readBalance(balanceFile));
        System.out.flush();
        Thread.sleep(120000L);
        throw new IllegalStateException("父进程未在超时前 kill -9");
    }

    private static void recover(Path dir, String stage, String action) throws Exception {
        String[] meta = new String(Files.readAllBytes(dir.resolve("probe-op.txt")), StandardCharsets.UTF_8)
                .trim().split("\n");
        String op = meta[0];
        String pointKey = meta[1];
        String setupStage = meta.length >= 3 ? meta[2].trim() : stage;
        Path balanceFile = dir.resolve("probe-balance.txt");
        Path itemsFile = dir.resolve("probe-items.log");

        if ("concurrent-refund".equals(action)) {
            // P0-01：真实扣费后崩溃 + 16 线程并发 /xrs claims refund，只允许一次 deposit。
            installVault(balanceFile, 0);
            TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));
            XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
            plugin.getLootManager().loadAll();
            SearchManager manager = plugin.getSearchManager();
            manager.load();
            Storage storage = plugin.getStorage();
            int pendingBefore = storage.pendingClaims().size();
            check(pendingBefore == 1, "并发对账前应有 1 条未决记录，实际 " + pendingBefore);
            check(Math.abs(readBalance(balanceFile) - CHARGED) < 0.0001D,
                    "并发对账前余额应为 " + CHARGED + " 实际 " + readBalance(balanceFile));
            // 启动恢复先把 WITHDRAWING（余额差不足以确认扣费）放入人工对账队列，且不调用 deposit。
            int recovered = manager.recoverPendingClaims();
            pumpScheduler();
            check(recovered == 0, "自动恢复不得处理余额不匹配的 WITHDRAWING: recovered=" + recovered);
            check(FakeEconomy.depositCalls == 0, "自动恢复不得调用 deposit");
            check(manager.isPendingReconciliation(op), "记录必须进入人工对账队列");
            check(storage.pendingClaims().size() == 1, "记录必须保留未决");

            final int threads = 16;
            final ExecutorService pool = Executors.newFixedThreadPool(threads);
            final CountDownLatch ready = new CountDownLatch(threads);
            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(threads);
            final AtomicInteger wins = new AtomicInteger();
            final List<Throwable> failures = java.util.Collections.synchronizedList(
                    new java.util.ArrayList<Throwable>());
            for (int i = 0; i < threads; i++) {
                final String actor = "probe-admin-" + i;
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        ready.countDown();
                        try {
                            start.await();
                            if (manager.resolveReconciliation(op, true, actor)) {
                                wins.incrementAndGet();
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
                check(ready.await(10L, TimeUnit.SECONDS), "并发线程未就绪");
                start.countDown();
                check(done.await(30L, TimeUnit.SECONDS), "并发对账未在超时前完成");
            } finally {
                pool.shutdownNow();
            }
            check(failures.isEmpty(), "并发对账抛出异常: " + failures);
            check(wins.get() == 1, "16 次并发 resolveReconciliation 只能成功 1 次，实际 " + wins.get());
            check(FakeEconomy.depositCalls == 1, "Vault deposit 必须恰好 1 次，实际 " + FakeEconomy.depositCalls);
            check(FakeEconomy.depositSuccesses == 1,
                    "Vault deposit 成功必须恰好 1 次，实际 " + FakeEconomy.depositSuccesses);
            check(Math.abs(readBalance(balanceFile) - INITIAL) < 0.0001D,
                    "并发退款后余额应为 " + INITIAL + " 实际 " + readBalance(balanceFile));
            check(storage.pendingClaims().isEmpty(), "终态后不得残留未决记录");
            check(!manager.isPendingReconciliation(op), "终态后不得残留对账队列项");
            storage.close();

            XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
            reopened.getLootManager().loadAll();
            reopened.getSearchManager().load();
            int depositsBeforeRepeat = FakeEconomy.depositCalls;
            check(reopened.getStorage().pendingClaims().isEmpty(), "重启后磁盘仍残留未决日志");
            check(reopened.getSearchManager().recoverPendingClaims() == 0, "重启恢复不得重复处理");
            check(FakeEconomy.depositCalls == depositsBeforeRepeat, "重启恢复不得再次退款");
            check(!reopened.getSearchManager().resolveReconciliation(op, true, "probe-admin-late"),
                    "终态后的 operationId 不得再次退款");
            check(Math.abs(readBalance(balanceFile) - INITIAL) < 0.0001D, "重启后余额被再次改动");
            reopened.getStorage().close();

            double netLoss = INITIAL - readBalance(balanceFile);
            System.out.println("[probe] VERIFY_OK stage=" + setupStage + " action=concurrent-refund op=" + op
                    + " pendingBefore=" + pendingBefore + " recovered=0"
                    + " adminApplied=1 adminRefunds=1 concurrentWins=" + wins.get()
                    + " depositCalls=" + FakeEconomy.depositCalls
                    + " balance=" + readBalance(balanceFile) + " items=" + itemCount(itemsFile)
                    + " cooldown=0 netLoss=" + netLoss + " repeatRecovered=0");
            clearVault();
            return;
        }

        if ("hold-after-refunding-deposit".equals(action)) {
            // P0-01：人工退款已持久化 REFUNDING 且 deposit 成功一次，但 REFUNDED 终态写入被注入失败；
            // 此时进程被 SIGKILL，磁盘上只留下 REFUNDING（余额已加回 100）。
            installVault(balanceFile, 0);
            TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));
            XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
            plugin.getLootManager().loadAll();
            SearchManager manager = plugin.getSearchManager();
            manager.load();
            Storage storage = plugin.getStorage();
            check(storage.pendingClaims().size() == 1, "REFUNDING 崩溃窗口应有 1 条未决记录");
            replaceJournalWithRefundedFailure(storage, dir);
            boolean resolved = manager.resolveReconciliation(op, true, "probe-admin");
            check(!resolved, "REFUNDED 终态写入失败时不得报告对账成功");
            check(FakeEconomy.depositCalls == 1 && FakeEconomy.depositSuccesses == 1,
                    "hold 阶段 deposit 应已成功一次: calls=" + FakeEconomy.depositCalls
                            + " successes=" + FakeEconomy.depositSuccesses);
            check(Math.abs(readBalance(balanceFile) - INITIAL) < 0.0001D,
                    "hold 阶段余额应为 " + INITIAL + " 实际 " + readBalance(balanceFile));
            List<ClaimJournal.ClaimRecord> left = storage.pendingClaims();
            check(left.size() == 1 && "REFUNDING".equals(left.get(0).state.name()),
                    "REFUNDED 终态失败后必须停留在 REFUNDING: "
                            + (left.isEmpty() ? "empty" : left.get(0).state));
            System.out.println("[probe] RECOVER_READY op=" + op + " pending=1 state=REFUNDING"
                    + " balance=" + readBalance(balanceFile) + " depositCalls=" + FakeEconomy.depositCalls
                    + " adminRefunds=1");
            System.out.flush();
            Thread.sleep(120000L);
            throw new IllegalStateException("父进程未在 REFUNDING 崩溃窗口 kill -9");
        }

        if ("hold-before-recover".equals(action)) {
            // 第二次崩溃：恢复进程已加载未决 WAL，但尚未执行任何退款/回滚即被 SIGKILL。
            XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
            plugin.getLootManager().loadAll();
            plugin.getSearchManager().load();
            int pending = plugin.getStorage().pendingClaims().size();
            check(pending == 1, "hold 阶段应读到 1 条未决记录，实际 " + pending);
            check(Math.abs(readBalance(balanceFile) - CHARGED) < 0.0001D,
                    "hold 阶段不得改变余额: " + readBalance(balanceFile));
            System.out.println("[probe] RECOVER_READY op=" + op + " pending=" + pending
                    + " balance=" + readBalance(balanceFile));
            System.out.flush();
            Thread.sleep(120000L);
            throw new IllegalStateException("父进程未在第二次崩溃窗口 kill -9");
        }

        boolean noVault = "no-vault".equals(action);
        int depositMode = "refund-return-false".equals(action) ? 1
                : ("refund-throw".equals(action) ? 2 : 0);
        if (!noVault) {
            installVault(balanceFile, depositMode);
        } else {
            clearVault();
        }
        TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));

        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        manager.load();
        Storage storage = plugin.getStorage();
        List<ClaimJournal.ClaimRecord> initialPending = storage.pendingClaims();
        int pendingBefore = initialPending.size();
        String initialState = initialPending.isEmpty() ? "" : initialPending.get(0).state.name();

        boolean chargedCrash = "after_charge".equals(setupStage) || "vault_missing".equals(setupStage)
                || "refund_fail_return".equals(setupStage) || "refund_fail_throw".equals(setupStage)
                || "second_crash".equals(setupStage);
        boolean nanStage = "nan_balance".equals(setupStage);
        boolean externalStage = "external_tx".equals(setupStage);
        boolean refundingCrash = "refunding_crash".equals(setupStage);
        // P0-01：上一次人工退款已持久化 REFUNDING，但 deposit 明确失败（返回 false/抛异常）留下意图；
        // 恢复时余额仍等于退款前快照 => 证据明确“尚未退款”，允许且只允许重试一次 deposit 并写终态。
        boolean refundingRetry = !refundingCrash && "REFUNDING".equals(initialState);
        boolean awaitingReward = "after_reveal".equals(setupStage) || "after_commit".equals(setupStage);
        boolean refundDecision = chargedCrash;

        // 该阶段“处理完成”后的最终账本，第一次恢复与幂等重跑都用它做断言。
        double finalBalance;
        int finalItems;
        boolean finalCooldown;
        if (awaitingReward) {
            finalBalance = CHARGED;
            finalItems = 1;
            finalCooldown = true;
        } else if (externalStage) {
            finalBalance = 70.0D;
            finalItems = 0;
            finalCooldown = false;
        } else {
            // before_charge / nan_balance：未扣费回滚；charged：管理员确认后退款一次。
            finalBalance = INITIAL;
            finalItems = 0;
            finalCooldown = false;
        }

        if (pendingBefore == 0) {
            // 幂等重跑：第一条恢复已经处理完，这里只允许“什么都不做”。
            int depositsBefore = FakeEconomy.depositCalls;
            int recovered = manager.recoverPendingClaims();
            check(recovered == 0, "幂等重跑不得再处理未决记录: " + recovered);
            check(FakeEconomy.depositCalls == depositsBefore, "幂等重跑不得再次退款");
            check(!manager.isPendingReconciliation(op), "已处理的操作不得重新进入对账队列");
            check(Math.abs(readBalance(balanceFile) - finalBalance) < 0.0001D,
                    "幂等重跑改变了余额: expected=" + finalBalance + " actual=" + readBalance(balanceFile));
            check(itemCount(itemsFile) == finalItems,
                    "幂等重跑改变了物品账本: " + itemCount(itemsFile));
            check(storage.pendingClaims().isEmpty(), "幂等重跑后仍有未决记录");
            long idleCooldown = storage.getLastLoot(OWNER, pointKey);
            storage.close();
            System.out.println("[probe] VERIFY_OK stage=" + setupStage + " action=" + action + " op=" + op
                    + " pendingBefore=0 recovered=0 adminApplied=0 adminRefunds=0"
                    + " depositCalls=" + FakeEconomy.depositCalls
                    + " balance=" + readBalance(balanceFile) + " items=" + itemCount(itemsFile)
                    + " cooldown=" + idleCooldown
                    + " netLoss=" + (INITIAL - readBalance(balanceFile) - (externalStage ? 30.0D : 0.0D))
                    + " repeatRecovered=0");
            clearVault();
            return;
        }

        int recovered = manager.recoverPendingClaims();
        pumpScheduler();
        int pendingAfter = storage.pendingClaims().size();
        List<ClaimJournal.ClaimRecord> remaining = storage.pendingClaims();
        int depositsDuringRecovery = FakeEconomy.depositCalls;

        if (noVault) {
            // Vault 不可用时只能保留：不删除未决、不动钱包、不发奖。
            check(pendingBefore == 1, "Vault 缺失场景应有 1 条未决记录，实际 " + pendingBefore);
            check(recovered == 0, "Vault 缺失时不得处理未决记录: recovered=" + recovered);
            check(pendingAfter == 1, "Vault 缺失时不得删除未决记录: pending=" + pendingAfter);
            check(depositsDuringRecovery == 0, "Vault 缺失时不得调用 deposit");
            check(Math.abs(readBalance(balanceFile) - CHARGED) < 0.0001D,
                    "Vault 缺失时余额不得被改动: expected=" + CHARGED + " actual=" + readBalance(balanceFile));
            check(manager.isPendingReconciliation(op), "Vault 缺失时记录必须进入人工对账队列");
            storage.close();
            System.out.println("[probe] VERIFY_RETAINED_OK stage=" + setupStage + " action=" + action
                    + " op=" + op + " pending=" + pendingAfter + " state=" + remaining.get(0).state
                    + " balance=" + readBalance(balanceFile) + " items=" + itemCount(itemsFile)
                    + " recovered=0 depositCalls=0");
            clearVault();
            return;
        }

        if (refundingCrash) {
            // P0-01：REFUNDING 落盘且 deposit 已成功一次后崩溃；重启只允许核对余额补写终态，绝不再次加款。
            check(pendingBefore == 1, "REFUNDING 崩溃后应有 1 条未决记录，实际 " + pendingBefore);
            check(depositsDuringRecovery == 0,
                    "REFUNDING 恢复不得再次调用 deposit，实际 " + depositsDuringRecovery);
            check(Math.abs(readBalance(balanceFile) - INITIAL) < 0.0001D,
                    "REFUNDING 恢复不得改变余额: expected=" + INITIAL + " actual=" + readBalance(balanceFile));
            check(itemCount(itemsFile) == 0, "未决领奖不得发奖");
            check(recovered == 1, "REFUNDING 记录必须核对已退款并补写终态: recovered=" + recovered);
            check(pendingAfter == 0, "补写 REFUNDED 终态后应清空未决记录: pending=" + pendingAfter);
            check(!manager.isPendingReconciliation(op), "终态后不应再留在人工对账队列");
        } else if (refundingRetry) {
            // P0-01：REFUNDING + 余额等于退款前快照（明确未退款）：恢复重试一次 deposit 并落终态。
            check(pendingBefore == 1, "REFUNDING 重试场景应有 1 条未决记录，实际 " + pendingBefore);
            check(recovered == 1, "REFUNDING 未退款证据下恢复必须完成退款并写终态: recovered=" + recovered);
            check(depositsDuringRecovery == 1,
                    "REFUNDING 明确未退款时应重试一次 deposit，实际 " + depositsDuringRecovery);
            check(pendingAfter == 0, "退款成功后应写入 REFUNDED 终态: pending=" + pendingAfter);
            check(Math.abs(readBalance(balanceFile) - INITIAL) < 0.0001D,
                    "重试退款后余额应为 " + INITIAL + " 实际 " + readBalance(balanceFile));
            check(itemCount(itemsFile) == 0, "未决领奖不得发奖");
            check(!manager.isPendingReconciliation(op), "终态后不应再留在人工对账队列");
        } else if (!awaitingReward) {
            double afterCrash = externalStage ? 70.0D : (chargedCrash ? CHARGED : INITIAL);
            check(pendingBefore == 1, "崩溃后应有 1 条未决记录，实际 " + pendingBefore);
            check(depositsDuringRecovery == 0,
                    "自动恢复绝不能调用 deposit（余额差不是退款的充分证据），实际 " + depositsDuringRecovery);
            check(Math.abs(readBalance(balanceFile) - afterCrash) < 0.0001D,
                    "自动恢复阶段余额不得变化: expected=" + afterCrash + " actual=" + readBalance(balanceFile));
            check(itemCount(itemsFile) == 0, "未决领奖不得发奖");
            if ("before_charge".equals(setupStage)) {
                check(recovered == 1, "余额未动的 WITHDRAWING 必须自动回滚: recovered=" + recovered);
                check(pendingAfter == 0, "余额未动时应清空未决记录: pending=" + pendingAfter);
                check(!manager.isPendingReconciliation(op), "未扣费记录不应进入人工对账队列");
            } else {
                check(recovered == 0, "无法确认经济状态时不得自动处理: recovered=" + recovered);
                check(pendingAfter == 1, "无法确认经济状态时必须保留未决: pending=" + pendingAfter);
                check(manager.isPendingReconciliation(op), "无法确认经济状态的记录必须进入人工对账队列");
            }
        }

        int adminRefunds = 0;
        boolean adminApplied = false;
        if (!"before_charge".equals(setupStage) && !refundingCrash && !refundingRetry && !awaitingReward) {
            boolean resolved = manager.resolveReconciliation(op, refundDecision, "probe-admin");
            if (depositMode != 0) {
                // 管理员确认退款时经济插件仍失败：必须留在队列里可重试，不能丢单。
                check(!resolved, "退款失败时人工对账必须返回 false");
                check(storage.pendingClaims().size() == 1, "退款失败后未决记录必须保留");
                check(manager.isPendingReconciliation(op), "退款失败后记录必须仍在人工对账队列");
                check(Math.abs(readBalance(balanceFile) - CHARGED) < 0.0001D,
                        "退款失败时余额不得变化: " + readBalance(balanceFile));
                storage.close();
                System.out.println("[probe] VERIFY_RETAINED_OK stage=" + setupStage + " action=" + action
                        + " op=" + op + " pending=1 balance=" + readBalance(balanceFile)
                        + " items=0 recovered=0 depositCalls=" + FakeEconomy.depositCalls
                        + " depositMode=" + depositMode);
                clearVault();
                return;
            }
            check(resolved, "管理员确认后必须处理成功: op=" + op + " refund=" + refundDecision);
            adminApplied = true;
            adminRefunds = refundDecision ? 1 : 0;
        }

        check(storage.pendingClaims().isEmpty(), "处理后不得残留未决日志: "
                + storage.pendingClaims().size());
        check(Math.abs(readBalance(balanceFile) - finalBalance) < 0.0001D,
                "余额不一致: expected=" + finalBalance + " actual=" + readBalance(balanceFile));
        check(itemCount(itemsFile) == finalItems,
                "物品账本次数不一致: expected=" + finalItems + " actual=" + itemCount(itemsFile));
        long persistedCooldown = storage.getLastLoot(OWNER, pointKey);
        check(finalCooldown ? persistedCooldown > 0L : persistedCooldown == 0L,
                "冷却内存状态不一致: stage=" + setupStage + " cooldown=" + persistedCooldown);
        storage.close();

        // 重开持久化文件验证冷却/标记/未决清理真实落盘，并确认重复恢复不重复退款或发奖。
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getLootManager().loadAll();
        reopened.getSearchManager().load();
        int persistedPending = reopened.getStorage().pendingClaims().size();
        check(persistedPending == 0, "重启后磁盘仍残留未决日志: " + persistedPending);
        long diskCooldown = reopened.getStorage().getLastLoot(OWNER, pointKey);
        check(finalCooldown ? diskCooldown > 0L : diskCooldown == 0L,
                "冷却磁盘状态不一致: stage=" + setupStage + " cooldown=" + diskCooldown);
        int depositsBeforeRepeat = FakeEconomy.depositCalls;
        int again = reopened.getSearchManager().recoverPendingClaims();
        check(again == 0, "二次恢复不得重复处理: " + again);
        check(FakeEconomy.depositCalls == depositsBeforeRepeat, "二次恢复不得再次退款");
        check(!reopened.getSearchManager().resolveReconciliation(op, refundDecision, "probe-admin"),
                "已处理的 operationId 不得重复对账");
        check(Math.abs(readBalance(balanceFile) - finalBalance) < 0.0001D, "二次恢复导致资金重复变化");
        check(itemCount(itemsFile) == finalItems, "二次恢复导致物品重复发放");
        check(reopened.getStorage().pendingClaims().isEmpty(), "二次恢复后仍有未决记录");
        reopened.getStorage().close();

        double externalSpend = externalStage ? 30.0D : 0.0D;
        double netLoss = INITIAL - readBalance(balanceFile) - externalSpend;
        System.out.println("[probe] VERIFY_OK stage=" + setupStage + " action=" + action + " op=" + op
                + " pendingBefore=" + pendingBefore + " recovered=" + recovered
                + " adminApplied=" + (adminApplied ? 1 : 0) + " adminRefunds=" + adminRefunds
                + " depositCalls=" + FakeEconomy.depositCalls
                + " balance=" + readBalance(balanceFile) + " items=" + itemCount(itemsFile)
                + " cooldown=" + diskCooldown + " netLoss=" + netLoss + " repeatRecovered=0");
        clearVault();
    }

    /** 注入一次 REFUNDED 终态追加失败，模拟 deposit 成功后终态落盘遇到瞬时磁盘故障。 */
    private static void replaceJournalWithRefundedFailure(Storage storage, Path dir) throws Exception {
        Field field = YamlStorage.class.getDeclaredField("claimJournal");
        field.setAccessible(true);
        ClaimJournal old = (ClaimJournal) field.get(storage);
        if (old != null) {
            old.close();
        }
        final AtomicBoolean fired = new AtomicBoolean(false);
        Consumer<String> hook = new Consumer<String>() {
            @Override
            public void accept(String operation) {
                if (operation != null && operation.contains("REFUNDED")
                        && fired.compareAndSet(false, true)) {
                    throw new IllegalStateException("injected WAL failure: " + operation);
                }
            }
        };
        ClaimJournal journal = new ClaimJournal(dir.resolve("claims.journal").toFile(), null, hook);
        field.set(storage, journal);
    }

    private static void pumpScheduler() {
        FakeScheduler scheduler = FakeBukkit.scheduler();
        for (int round = 0; round < 20; round++) {
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled && task.async && task.delay >= 0L && task.period <= 0L) {
                    task.run();
                }
            }
        }
        scheduler.clear();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void installVault(Path balanceFile, int depositMode) throws Exception {
        FakeEconomy.balanceFile = balanceFile;
        FakeEconomy.depositMode = depositMode;
        FakeEconomy.withdrawMode = 0;
        FakeEconomy.balanceMode = 0;
        FakeEconomy.depositCalls = 0;
        FakeEconomy.depositSuccesses = 0;
        setStatic("getBalance", FakeEconomy.class.getMethod("getBalance", OfflinePlayer.class));
        setStatic("has", FakeEconomy.class.getMethod("has", OfflinePlayer.class, double.class));
        setStatic("withdraw", FakeEconomy.class.getMethod("withdrawPlayer", OfflinePlayer.class, double.class));
        setStatic("deposit", FakeEconomy.class.getMethod("depositPlayer", OfflinePlayer.class, double.class));
        setStatic("success", Response.class.getMethod("transactionSuccess"));
        // 最后发布 economy，与 VaultHook.init 的发布顺序一致。
        setStatic("economy", new FakeEconomy());
    }

    private static void clearVault() throws Exception {
        setStatic("economy", null);
        setStatic("getBalance", null);
        setStatic("has", null);
        setStatic("withdraw", null);
        setStatic("deposit", null);
        setStatic("success", null);
    }

    private static void setStatic(String name, Object value) throws Exception {
        Field field = VaultHook.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }

    private static double readBalance(Path file) throws Exception {
        return Double.parseDouble(new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim());
    }

    private static void writeBalance(Path file, double value) throws Exception {
        Files.write(file, (Double.toString(value) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static int itemCount(Path file) throws Exception {
        if (!Files.exists(file)) {
            return 0;
        }
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int count = 0;
        for (String line : lines) {
            if (!line.trim().isEmpty()) {
                count++;
            }
        }
        return count;
    }
}
