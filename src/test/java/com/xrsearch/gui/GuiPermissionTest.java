package com.xrsearch.gui;

import com.xrsearch.XrSearchContext;
import com.xrsearch.loot.LootTable;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** P0-02：GUI 点击与聊天回调必须重新校验在线、edit 权限、表身份/版本。 */
class GuiPermissionTest {
    private XrSearchContext plugin;
    private ChatInputManager chatInput;
    private GuiListener listener;
    private Player player;
    private PlayerState state;
    private LootTable table;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIAMOND, 100));
        plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        chatInput = new ChatInputManager(plugin);
        listener = new GuiListener(plugin, chatInput);
        player = FakeBukkit.createPlayer("Editor", "world");
        state = FakeBukkit.state(player);
        state.defaultPermission = false;
        state.grantedPermissions.add("xrsearch.command.edit");
        table = plugin.getLootManager().getTable("civilian");
        assertNotNull(table);
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) plugin.getStorage().close();
        FakeBukkit.uninstall();
    }

    private String plainMessages() {
        return org.bukkit.ChatColor.stripColor(String.join("\n", state.messages));
    }

    private InventoryClickEvent openEditorAndClick(int slot) {
        EditorHolder holder = new EditorHolder(table, EditorHolder.Type.SETTINGS, -1, 0);
        Inventory inventory = org.bukkit.Bukkit.createInventory(holder, 54, "editor");
        holder.setInventory(inventory);
        player.openInventory(inventory);
        state.openInventory = (com.xrsearch.testsupport.FakeInventory) inventory;
        return new InventoryClickEvent(state.view(), InventoryType.SlotType.CONTAINER, slot,
                ClickType.LEFT, InventoryAction.PICKUP_ALL);
    }

    @Test
    void permissionRevokedAfterOpenClosesEditorAndDoesNotMutate() {
        InventoryClickEvent event = openEditorAndClick(10);
        state.grantedPermissions.clear();
        listener.onClick(event);
        assertTrue(event.isCancelled());
        assertTrue(state.closeCount >= 1, "撤权后必须关闭编辑器");
        assertTrue(plainMessages().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "必须提示无权限: " + state.messages);
    }

    @Test
    void offlinePlayerClickIsRejectedAndClosed() {
        InventoryClickEvent event = openEditorAndClick(10);
        state.online = false;
        listener.onClick(event);
        assertTrue(event.isCancelled());
        assertTrue(state.closeCount >= 1, "离线玩家点击必须关闭界面");
    }

    @Test
    void staleTableAfterReloadClosesOldEditor() {
        InventoryClickEvent event = openEditorAndClick(53);
        plugin.getLootManager().loadAll();
        listener.onClick(event);
        assertTrue(state.closeCount >= 1, "重载后旧表界面必须关闭");
        assertTrue(plainMessages().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("editor.expired"))),
                "应提示界面已过期: " + state.messages);
    }

    @Test
    void chatCallbackIsDroppedWhenPermissionRevokedOrTableReloaded() throws Exception {
        final AtomicBoolean called = new AtomicBoolean(false);
        chatInput.request(player, table, "prompt", new java.util.function.Consumer<String>() {
            @Override public void accept(String value) { called.set(true); }
        });
        Method handle = ChatInputManager.class.getDeclaredMethod("handleMessage", Player.class, String.class);
        handle.setAccessible(true);
        // 正常情况：输入回调调度到玩家线程后执行
        assertTrue(Boolean.TRUE.equals(handle.invoke(chatInput, player, "5")));
        FakeScheduler.Task region = FakeBukkit.scheduler().lastSync();
        assertNotNull(region);
        region.run();
        assertTrue(called.get(), "在线且有权限时输入回调应执行");

        called.set(false);
        chatInput.request(player, table, "prompt", new java.util.function.Consumer<String>() {
            @Override public void accept(String value) { called.set(true); }
        });
        state.grantedPermissions.clear();
        handle.invoke(chatInput, player, "6");
        region = FakeBukkit.scheduler().lastSync();
        region.run();
        assertFalse(called.get(), "撤权后聊天回调不得修改表");

        state.grantedPermissions.add("xrsearch.command.edit");
        called.set(false);
        chatInput.request(player, table, "prompt", new java.util.function.Consumer<String>() {
            @Override public void accept(String value) { called.set(true); }
        });
        plugin.getLootManager().loadAll();
        handle.invoke(chatInput, player, "7");
        region = FakeBukkit.scheduler().lastSync();
        region.run();
        assertFalse(called.get(), "重载后旧表对象的聊天回调不得写入新表");
    }
}
