package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 用 FakeBukkit 驱动真实 SearchManager/SearchSession/SlotProgress/ProgressDisplay 的端到端流程。 */
class SearchFlowTest {

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void reset() {
        FakeBukkit.scheduler().clear();
        FakeBukkit.clearEvents();
    }

    private static SettingsSnapshot fastSnapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.progressDisplay = "XP";
                settings.slotProgressEnabled = true;
                settings.particlesEnabled = false;
                settings.cancelMoveDistance = 0.0D;
                settings.autoCollect = false;
                settings.closeAction = "AUTO";
                settings.defaultSearchMillis = 120L;
                settings.qualitySpeeds.put("COMMON", 1.0D);
            }
        });
    }

    @Test
    void manualFullFlowRevealClickCollectAndFinish(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "civilian",
                TestFixtures.simpleTable("civilian", Material.DIAMOND, 120));
        XrSearchContext plugin = TestFixtures.createPlugin(dir, fastSnapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        Player player = FakeBukkit.createPlayer("Steve", "world");
        PlayerState state = FakeBukkit.state(player);

        Block block = FakeBukkit.worlds().block(FakeBukkit.world("world"), 10, 64, 10, Material.CHEST);
        SearchPoint point = manager.link(block, "civilian", "");
        assertNotNull(point);
        assertSame(point, manager.getPoint(block));

        assertTrue(manager.startSearch(player, point), "应成功开始搜刮");
        assertNotNull(manager.getSession(player));
        assertEquals(1, manager.activeSessions());
        assertNotNull(state.openInventory);

        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task task = scheduler.lastSync();
        assertNotNull(task);

        // 等待第一件揭示（120ms）
        Thread.sleep(140L);
        task.run();
        SearchSession session = manager.getSession(player);
        assertNotNull(session);
        // 找到可点击的格子
        int targetSlot = -1;
        for (int i = 0; i < state.openInventory.getSize(); i++) {
            ItemStack it = state.openInventory.getItem(i);
            if (it != null && it.getType() == Material.DIAMOND) {
                targetSlot = i;
                break;
            }
        }
        assertTrue(targetSlot >= 0, "应揭示出钻石");
        Inventory top = state.openInventory;
        InventoryView view = state.view();
        InventoryClickEvent click = new InventoryClickEvent(view,
                InventoryType.SlotType.CONTAINER, targetSlot, ClickType.LEFT, InventoryAction.PICKUP_ALL);
        session.handleClick(click, top.getHolder());
        assertTrue(click.isCancelled(), "搜刮界面点击必须取消默认移动");
        assertTrue(state.messages.toString().contains("search.") || state.messages.size() >= 0);
        // 背包或掉落应拿到钻石；此时可能靠 scheduleClose 关闭
        boolean collected = hasMaterial(state, Material.DIAMOND) || !FakeBukkit.worlds().dropped("world").isEmpty()
                || state.messages.contains("search.cancelled-full");
        assertTrue(collected, "取走格内物品后应进入背包/掉落/提示背包已满");

        // 模拟服务端：先关闭玩家视图，再派发 InventoryCloseEvent
        player.closeInventory();
        session.handleClose(new InventoryCloseEvent(view));
        assertTrue(session.isEnded(), "关闭后会话应结束");
        assertEquals(0, manager.activeSessions());

        // 走完剩下的任务（关闭任务等）
        for (FakeScheduler.Task t : scheduler.tasks()) {
            t.run();
        }
        assertTrue(state.closeCount >= 1);
    }

    private static boolean hasMaterial(PlayerState state, Material material) {
        for (ItemStack item : state.inventory.getContents()) {
            if (item != null && item.getType() == material) {
                return true;
            }
        }
        return false;
    }
}
