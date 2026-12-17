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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.Paths;
import java.util.List;
import java.util.UUID;

/**
 * P0-03 真实进程 kill -9 探针（由 verification/crash-recovery-test.sh 驱动）。
 * setup 模式推进到指定阶段后挂起，等待父进程 SIGKILL；recover 模式在全新 JVM 中
 * 启动恢复并断言资金、物品、冷却与未决日志的最终一致性。
 */
public final class CrashRecoveryProbe {

    public static final class FakeEconomy {
        static volatile Path balanceFile;
        public Response depositPlayer(OfflinePlayer player, double amount) {
            try {
                double balance = readBalance(balanceFile) + amount;
                writeBalance(balanceFile, balance);
                System.out.println("[probe] 离线退款 " + player.getUniqueId() + " +" + amount + " -> " + balance);
                return new Response();
            } catch (Exception failure) {
                throw new RuntimeException(failure);
            }
        }
    }

    public static final class Response {
        public boolean transactionSuccess() { return true; }
    }

    private static final UUID OWNER = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String TABLE = "civilian";
    private static final double PRICE = 12.5D;

    private CrashRecoveryProbe() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            throw new IllegalArgumentException("usage: CrashRecoveryProbe <setup|recover> <dir> <stage>");
        }
        String mode = args[0];
        Path dir = Paths.get(args[1]);
        String stage = args[2];
        FakeBukkit.install();
        try {
            if ("setup".equals(mode)) {
                setup(dir, stage);
            } else if ("recover".equals(mode)) {
                recover(dir, stage);
            } else {
                throw new IllegalArgumentException("unknown mode " + mode);
            }
        } finally {
            FakeBukkit.uninstall();
        }
        // 正常路径显式退出，避免非 daemon 线程悬挂；setup 已由 SIGKILL 终止。
        System.exit(0);
    }

    private static void setup(Path dir, String stage) throws Exception {
        Files.createDirectories(dir);
        Path balanceFile = dir.resolve("probe-balance.txt");
        Path itemsFile = dir.resolve("probe-items.log");
        writeBalance(balanceFile, 100.0D);
        if (Files.exists(itemsFile)) Files.delete(itemsFile);
        TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 61, 64, 61, Material.CHEST);
        SearchPoint point = manager.link(block, TABLE, "");
        if (point == null) throw new IllegalStateException("link 失败");
        manager.saveNow();
        Storage storage = plugin.getStorage();
        String op = "crash-" + stage + "-" + UUID.randomUUID();
        long now = System.currentTimeMillis();
        if (!storage.beginClaimNow(op, OWNER, point.key(), now, PRICE)) {
            throw new IllegalStateException("beginClaimNow 失败");
        }
        if (!storage.markClaimPaidNow(op)) {
            throw new IllegalStateException("markClaimPaidNow 失败");
        }
        // 模拟 Vault 已扣费：余额 100 -> 100-PRICE。
        writeBalance(balanceFile, 100.0D - PRICE);
        Files.write(dir.resolve("probe-op.txt"), (op + "\n" + point.key()).getBytes(StandardCharsets.UTF_8));
        if (!"after_charge".equals(stage)) {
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
            pumpScheduler();
            storage.close();
            if (!storage.commitClaimNow(op, now)) {
                throw new IllegalStateException("commitClaimNow 失败");
            }
        }
        System.out.println("[probe] READY stage=" + stage + " op=" + op + " point=" + point.key());
        System.out.flush();
        Thread.sleep(120000L);
        throw new IllegalStateException("父进程未在超时前 kill -9");
    }

    private static void recover(Path dir, String stage) throws Exception {
        String[] meta = new String(Files.readAllBytes(dir.resolve("probe-op.txt")), StandardCharsets.UTF_8).trim().split("\\n");
        String op = meta[0];
        String pointKey = meta[1];
        Path balanceFile = dir.resolve("probe-balance.txt");
        Path itemsFile = dir.resolve("probe-items.log");
        installVault(balanceFile);
        TestFixtures.writeLootTable(dir, TABLE, TestFixtures.simpleTable(TABLE, Material.DIAMOND, 100));

        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        int pendingBefore = plugin.getStorage().pendingClaims().size();
        manager.load();
        int pendingAfterLoad = plugin.getStorage().pendingClaims().size();
        int recovered = manager.recoverPendingClaims();
        int autoRecovered = pendingBefore - pendingAfterLoad;
        pumpScheduler();
        plugin.getStorage().close();

        boolean paidRolledBack = "after_charge".equals(stage);
        double expectedBalance = paidRolledBack ? 100.0D : 100.0D - PRICE;
        int expectedItems = paidRolledBack ? 0 : 1;
        boolean expectedCooldown = !paidRolledBack;

        check(Math.abs(readBalance(balanceFile) - expectedBalance) < 0.0001D,
                "余额不一致: expected=" + expectedBalance + " actual=" + readBalance(balanceFile));
        check(itemCount(itemsFile) == expectedItems, "物品账本次数不一致: " + itemCount(itemsFile));
        check(plugin.getStorage().pendingClaims().isEmpty(), "恢复后不得残留未决日志");

        // 重新打开持久化文件验证冷却/标记是真的从磁盘恢复，而不只是内存态。
        XrSearchContext reopened = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        reopened.getLootManager().loadAll();
        reopened.getSearchManager().load();
        long persistedCooldown = reopened.getStorage().getLastLoot(OWNER, pointKey);
        check(expectedCooldown ? persistedCooldown > 0L : persistedCooldown == 0L,
                "冷却磁盘状态不一致: stage=" + stage + " cooldown=" + persistedCooldown);
        int again = reopened.getSearchManager().recoverPendingClaims();
        check(again == 0, "二次恢复不得重复处理: " + again);
        check(Math.abs(readBalance(balanceFile) - expectedBalance) < 0.0001D, "二次恢复导致资金重复变化");
        check(itemCount(itemsFile) == expectedItems, "二次恢复导致物品重复发放");
        check(reopened.getStorage().pendingClaims().isEmpty(), "二次恢复后仍有未决记录");
        reopened.getStorage().close();

        System.out.println("[probe] VERIFY_OK stage=" + stage + " op=" + op
                + " pendingBefore=" + pendingBefore + " autoRecovered=" + autoRecovered
                + " explicitRecovered=" + recovered + " balance=" + readBalance(balanceFile)
                + " items=" + itemCount(itemsFile) + " cooldown=" + persistedCooldown);
        clearVault();
    }

    private static void pumpScheduler() {
        FakeScheduler scheduler = FakeBukkit.scheduler();
        for (int round = 0; round < 12; round++) {
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled && task.delay >= 0L && task.period <= 0L) {
                    task.run();
                }
            }
        }
        scheduler.clear();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void installVault(Path balanceFile) throws Exception {
        FakeEconomy.balanceFile = balanceFile;
        Method deposit = FakeEconomy.class.getMethod("depositPlayer", OfflinePlayer.class, double.class);
        Method success = Response.class.getMethod("transactionSuccess");
        setStatic("economy", new FakeEconomy());
        setStatic("deposit", deposit);
        setStatic("success", success);
    }

    private static void clearVault() throws Exception {
        setStatic("economy", null);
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
        if (!Files.exists(file)) return 0;
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int count = 0;
        for (String line : lines) if (!line.trim().isEmpty()) count++;
        return count;
    }
}
