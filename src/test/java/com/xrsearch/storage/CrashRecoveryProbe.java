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

        public double getBalance(OfflinePlayer player) {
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
        if (!storage.beginClaimNow(op, OWNER, point.key(), now, PRICE)) {
            throw new IllegalStateException("beginClaimNow 失败");
        }
        if (!storage.markClaimWithdrawingNow(op, INITIAL)) {
            throw new IllegalStateException("markClaimWithdrawingNow(balanceBefore) 失败");
        }
        if ("before_charge".equals(stage)) {
            // operationId 经济账本：WITHDRAWING + 扣费前余额已落盘，但尚未调用 Vault 扣费即崩溃。
        } else {
            // P0-02：走真实 Vault 扣费，余额 100 -> 87.5；随后在写 PAID 前崩溃。
            Player player = FakeBukkit.createPlayer("Probe", "world");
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
                || "vault_missing".equals(stage) || "refund_fail_return".equals(stage)
                || "refund_fail_throw".equals(stage) || "second_crash".equals(stage)
                ? "WITHDRAWING(no-PAID)" : stage)
                + " balance=" + readBalance(balanceFile));
        System.out.flush();
        Thread.sleep(120000L);
        throw new IllegalStateException("父进程未在超时前 kill -9");
    }

    private static void recover(Path dir, String stage, String action) throws Exception {
        String[] meta = new String(Files.readAllBytes(dir.resolve("probe-op.txt")), StandardCharsets.UTF_8)
                .trim().split("\\n");
        String op = meta[0];
        String pointKey = meta[1];
        String setupStage = meta.length >= 3 ? meta[2].trim() : stage;
        Path balanceFile = dir.resolve("probe-balance.txt");
        Path itemsFile = dir.resolve("probe-items.log");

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
        int pendingBefore = storage.pendingClaims().size();
        int recovered = manager.recoverPendingClaims();
        pumpScheduler();
        int pendingAfter = storage.pendingClaims().size();
        List<ClaimJournal.ClaimRecord> remaining = storage.pendingClaims();

        boolean expectRetain = noVault || depositMode != 0;
        if (expectRetain) {
            check(pendingBefore == 1, "保留场景崩溃后应有 1 条未决记录，实际 " + pendingBefore);
            check(recovered == 0, "Vault 不可用/退款失败时不得处理未决记录: recovered=" + recovered);
            check(pendingAfter == 1, "Vault 不可用/退款失败时不得删除未决记录: pending=" + pendingAfter);
            check(remaining.get(0).state == ClaimJournal.State.WITHDRAWING
                            || remaining.get(0).state == ClaimJournal.State.PAID,
                    "未决状态应保持 WITHDRAWING/PAID: " + remaining.get(0).state);
            check(Math.abs(readBalance(balanceFile) - CHARGED) < 0.0001D,
                    "保留场景余额不得被改动: expected=" + CHARGED + " actual=" + readBalance(balanceFile));
            check(itemCount(itemsFile) == 0, "保留场景不得发奖");
            storage.close();
            System.out.println("[probe] VERIFY_RETAINED_OK stage=" + setupStage + " action=" + action
                    + " op=" + op + " pending=" + pendingAfter + " state=" + remaining.get(0).state
                    + " balance=" + readBalance(balanceFile) + " items=0 recovered=" + recovered);
            clearVault();
            return;
        }

        boolean chargedCrash = "after_charge".equals(setupStage) || "before_charge".equals(setupStage)
                || "vault_missing".equals(setupStage) || "refund_fail_return".equals(setupStage)
                || "refund_fail_throw".equals(setupStage) || "second_crash".equals(setupStage);
        double expectedBalance = chargedCrash ? INITIAL : CHARGED;
        int expectedItems = chargedCrash ? 0 : 1;
        boolean expectedCooldown = !chargedCrash;

        check(pendingAfter == 0, "恢复后不得残留未决日志: " + pendingAfter);
        check(Math.abs(readBalance(balanceFile) - expectedBalance) < 0.0001D,
                "余额不一致: expected=" + expectedBalance + " actual=" + readBalance(balanceFile));
        check(itemCount(itemsFile) == expectedItems,
                "物品账本次数不一致: expected=" + expectedItems + " actual=" + itemCount(itemsFile));
        long persistedCooldown = storage.getLastLoot(OWNER, pointKey);
        check(expectedCooldown ? persistedCooldown > 0L : persistedCooldown == 0L,
                "冷却内存状态不一致: stage=" + setupStage + " cooldown=" + persistedCooldown);
        storage.close();

        // 重开持久化文件验证冷却/标记/未决清理真实落盘，并确认重复恢复不重复退款或发奖。
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getLootManager().loadAll();
        reopened.getSearchManager().load();
        int persistedPending = reopened.getStorage().pendingClaims().size();
        check(persistedPending == 0, "重启后磁盘仍残留未决日志: " + persistedPending);
        long diskCooldown = reopened.getStorage().getLastLoot(OWNER, pointKey);
        check(expectedCooldown ? diskCooldown > 0L : diskCooldown == 0L,
                "冷却磁盘状态不一致: stage=" + setupStage + " cooldown=" + diskCooldown);
        int again = reopened.getSearchManager().recoverPendingClaims();
        check(again == 0, "二次恢复不得重复处理: " + again);
        check(Math.abs(readBalance(balanceFile) - expectedBalance) < 0.0001D, "二次恢复导致资金重复变化");
        check(itemCount(itemsFile) == expectedItems, "二次恢复导致物品重复发放");
        check(reopened.getStorage().pendingClaims().isEmpty(), "二次恢复后仍有未决记录");
        reopened.getStorage().close();

        System.out.println("[probe] VERIFY_OK stage=" + setupStage + " action=" + action + " op=" + op
                + " pendingBefore=" + pendingBefore + " recovered=" + recovered
                + " balance=" + readBalance(balanceFile) + " items=" + itemCount(itemsFile)
                + " cooldown=" + diskCooldown + " netLoss="
                + (INITIAL - readBalance(balanceFile)) + " repeatRecovered=0");
        clearVault();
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
