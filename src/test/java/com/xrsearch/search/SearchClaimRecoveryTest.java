package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.storage.ClaimJournal;
import com.xrsearch.storage.Storage;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** P0-03：真实开箱链路连接 ClaimJournal（PAID/AWARDED/COMMITTED）与启动未决恢复。 */
class SearchClaimRecoveryTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    public static final class FakeEconomy {
        double deposited = 0.0D;
        public Response depositPlayer(OfflinePlayer player, double amount) {
            deposited += amount;
            return new Response();
        }
    }

    public static final class Response {
        public boolean transactionSuccess() { return true; }
    }

    private static void installVault(FakeEconomy economy) throws Exception {
        Method deposit = FakeEconomy.class.getMethod("depositPlayer", OfflinePlayer.class, double.class);
        Method success = Response.class.getMethod("transactionSuccess");
        setStatic("economy", economy);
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

    @Test
    void startupRecoveryRefundsPaidAndCommitsAwardedExactlyOnce(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Recover", "world");
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 21, 64, 21, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        Storage storage = plugin.getStorage();
        FakeEconomy economy = new FakeEconomy();
        installVault(economy);
        try {
            long now = System.currentTimeMillis();
            String paidOp = "paid-op-1";
            String awardedOp = "awarded-op-2";
            assertTrue(storage.beginClaimNow(paidOp, player.getUniqueId(), point.key(), now, 7.5D));
            assertTrue(storage.markClaimPaidNow(paidOp));
            assertTrue(storage.beginClaimNow(awardedOp, player.getUniqueId(), point.key(), now, 2.5D));
            assertTrue(storage.markClaimPaidNow(awardedOp));
            assertTrue(storage.markClaimAwardedNow(awardedOp));
            assertEquals(2, storage.pendingClaims().size());

            int recovered = manager.recoverPendingClaims();
            assertEquals(2, recovered, "两条未决记录都必须处理");
            assertEquals(7.5D, economy.deposited, 0.0001D, "PAID 未发奖必须按离线 UUID 退款");
            assertTrue(storage.getLastLoot(player.getUniqueId(), point.key()) > 0L,
                    "AWARDED 必须幂等补写冷却");
            assertTrue(point.getGlobalResetAt() >= 0L);
            assertTrue(storage.pendingClaims().isEmpty(), "恢复后不得残留未决记录");
            int again = manager.recoverPendingClaims();
            assertEquals(0, again);
            assertEquals(7.5D, economy.deposited, 0.0001D, "重复恢复不得二次退款");
        } finally {
            clearVault();
            storage.close();
        }
    }

    @Test
    void realSessionMovesJournalPaidAwardedCommitted(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        SettingsSnapshot snapshot = TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override public void customize(Settings settings) {
                settings.progressDisplay = "XP";
                settings.slotProgressEnabled = true;
                settings.cancelMoveDistance = 0.0D;
                settings.autoCollect = false;
                settings.closeAction = "AUTO";
                settings.defaultSearchMillis = 100L;
                settings.qualitySpeeds.put("COMMON", 1.0D);
            }
        });
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot);
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("JournalPlayer", "world");
        PlayerState state = FakeBukkit.state(player);
        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 31, 64, 31, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        FakeBukkit.scheduler().clear();

        assertTrue(manager.startSearch(player, point));
        Storage storage = plugin.getStorage();
        List<ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        assertEquals(1, pending.size(), "开箱成功后必须有唯一未决 WAL");
        ClaimJournal.ClaimRecord record = pending.get(0);
        assertEquals(ClaimJournal.State.PAID, record.state, "扣费完成、奖励未可见时必须处于 PAID");
        assertEquals(player.getUniqueId(), record.owner);

        Thread.sleep(120L);
        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task tick = scheduler.lastSync();
        assertNotNull(tick);
        tick.run();
        pending = storage.pendingClaims();
        assertEquals(1, pending.size());
        assertEquals(ClaimJournal.State.AWARDED, pending.get(0).state,
                "首件奖励写入界面前必须推进到 AWARDED");

        SearchSession session = manager.getSession(player);
        assertNotNull(session);
        session.handleClose(new InventoryCloseEvent(state.view()));
        for (int round = 0; round < 8; round++) {
            boolean ran = false;
            for (FakeScheduler.Task task : scheduler.tasks()) {
                if (!task.cancelled) { task.run(); ran = true; }
            }
            if (!ran) break;
        }
        assertTrue(storage.pendingClaims().isEmpty(), "冷却提交成功后 WAL 必须 COMMITTED 并清空");
        assertTrue(storage.getLastLoot(player.getUniqueId(), point.key()) > 0L);
        storage.close();
    }
}
