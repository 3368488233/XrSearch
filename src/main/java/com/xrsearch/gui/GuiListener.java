package com.xrsearch.gui;

import com.xrsearch.XrSearch;
import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.loot.LootEntry;
import com.xrsearch.loot.LootTable;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.Text;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import com.xrsearch.search.SearchHolder;
import com.xrsearch.hook.CraftEngineHook;

/**
 * 编辑器点击处理。
 * <p>
 * 负责把界面上的每个按钮映射到具体的修改动作。
 */
public class GuiListener implements Listener {

    private final XrSearchContext plugin;
    private final ChatInputManager chatInput;

    public GuiListener(XrSearch plugin) {
        this((XrSearchContext) plugin, plugin.getChatInput());
    }

    public GuiListener(XrSearchContext plugin, ChatInputManager chatInput) {
        this.plugin = plugin;
        this.chatInput = chatInput;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof SearchHolder) {
            // 搜刮界面交给 SearchManager 处理
            return;
        }
        if (!(holder instanceof EditorHolder)) {
            return;
        }
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getWhoClicked();
        // 权限必须在每次点击时重新校验：玩家可能在打开编辑器后被撤权，
        // 也可能由第三方插件直接构造 EditorHolder 绕过 /xrs edit 入口。
        if (!player.isOnline() || !hasEditPermission(player)) {
            player.closeInventory();
            plugin.getMessages().send(player, "general.no-permission");
            return;
        }
        EditorHolder editor = (EditorHolder) holder;
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= event.getView().getTopInventory().getSize()) {
            return;
        }
        LootTable table = editor.getTable();
        if (table == null || !plugin.getLootManager().isCurrent(table)) {
            // /xrs reload 或网页保存后，旧界面还持有旧表对象；
            // 继续操作会把刚加载的新配置覆盖掉，必须直接关闭。
            player.closeInventory();
            plugin.getMessages().send(player, "editor.expired");
            return;
        }

        if (editor.getType() == EditorHolder.Type.MAIN) {
            handleMain(player, table, editor, slot, event);
            return;
        }
        if (editor.getType() == EditorHolder.Type.SETTINGS) {
            handleSettings(player, table, slot);
            return;
        }
        if (editor.getType() == EditorHolder.Type.ENTRY) {
            handleEntry(player, table, editor.getEntryIndex(), slot, event);
        }
    }

    /**
     * 编辑器界面禁止拖拽。
     * <p>
     * 只取消 InventoryClickEvent 不足以阻止拖拽：玩家仍可把背包物品拖进编辑器的
     * 按钮格，造成按钮被覆盖、物品被暂存甚至复制/丢失。搜刮界面已有同样的拖拽拦截，
     * 编辑器也必须补齐。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof EditorHolder) {
            event.setCancelled(true);
        }
    }

    /** 编辑权限：xrsearch.command.edit 或管理员总权限。GUI 每次操作与聊天输入回调都会重新检查。 */
    static boolean hasEditPermission(Player player) {
        return player != null && (player.hasPermission("xrsearch.command.edit")
                || player.hasPermission("xrsearch.admin"));
    }

    // ============================================================
    //  主界面
    // ============================================================

    private void handleMain(Player player, LootTable table, EditorHolder editor, int slot, InventoryClickEvent event) {
        if (slot < 45) {
            int index = editor.getPage() * 45 + slot;
            LootEntry entry = table.getEntry(index);
            if (entry == null) {
                return;
            }
            if (event.isRightClick()) {
                table.removeEntry(index);
                save(player, table);
                EditorGUI.openMain(player, table, editor.getPage());
                return;
            }
            if (event.isShiftClick()) {
                if (table.isFull()) {
                    plugin.getMessages().send(player, "command.table-full", "max", String.valueOf(LootTable.MAX_ENTRIES));
                    return;
                }
                if (!table.addEntryAt(index + 1, entry.copy())) {
                    plugin.getMessages().send(player, "command.table-full", "max", String.valueOf(LootTable.MAX_ENTRIES));
                    return;
                }
                save(player, table);
                EditorGUI.openMain(player, table, editor.getPage());
                return;
            }
            EditorGUI.openEntry(player, table, index);
            return;
        }
        if (slot == 45) {
            if (table.isFull()) {
                plugin.getMessages().send(player, "command.table-full", "max", String.valueOf(LootTable.MAX_ENTRIES));
                return;
            }
            ItemStack hand = Compat.getItemInMainHand(player);
            if (ItemUtil.isAir(hand)) {
                plugin.getMessages().send(player, "command.entry-empty-hand");
                return;
            }
            LootEntry entry = new LootEntry(hand.clone());
            String ceItem = CraftEngineHook.getCustomItemId(hand);
            if (ceItem != null) {
                entry.setCraftEngineItem(ceItem);
            }
            entry.setWeight(10.0D);
            entry.setChance(100.0D);
            entry.setMinAmount(hand.getAmount());
            entry.setMaxAmount(hand.getAmount());
            if (!table.addEntryAt(table.getEntries().size(), entry)) {
                // isFull() 与 addEntry() 之间存在网页/命令并发写入窗口；以实际添加结果为准，
                // 不能先保存再误报“已添加”。
                plugin.getMessages().send(player, "command.table-full",
                        "max", String.valueOf(LootTable.MAX_ENTRIES));
                return;
            }
            save(player, table);
            plugin.getMessages().send(player, "command.entry-added",
                    "index", String.valueOf(table.getEntries().size()),
                    "item", ItemUtil.displayNameWithAmount(hand));
            EditorGUI.openMain(player, table, editor.getPage());
            return;
        }
        if (slot == 46 && editor.getPage() > 0) {
            EditorGUI.openMain(player, table, editor.getPage() - 1);
            return;
        }
        if (slot == 47) {
            EditorGUI.openMain(player, table, editor.getPage() + 1);
            return;
        }
        if (slot == 48) {
            EditorGUI.openSettings(player, table);
            return;
        }
        if (slot == 53) {
            player.closeInventory();
        }
    }

    // ============================================================
    //  设置界面
    // ============================================================

    private void handleSettings(final Player player, final LootTable table, int slot) {
        switch (slot) {
            case 10:
                input(player, table, "editor.input-time", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        long millis = Text.parseDuration(value, Long.MIN_VALUE);
                        if (millis == Long.MIN_VALUE) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openSettings(player, table);
                            return;
                        }
                        table.setResetMillis(millis);
                        save(player, table);
                        plugin.getMessages().send(player, "command.time-set",
                                "table", table.getName(), "time", Text.formatTime(millis));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 11:
                table.setGlobal(!table.isGlobal());
                save(player, table);
                plugin.getMessages().send(player, "command.global-set",
                        "table", table.getName(), "value", table.isGlobal() ? "全局共享" : "个人独立");
                EditorGUI.openSettings(player, table);
                return;
            case 12:
                table.setAutoLoot(!table.isAutoLoot());
                save(player, table);
                plugin.getMessages().send(player, "command.autoloot-set",
                        "table", table.getName(), "value", table.isAutoLoot() ? "开启" : "关闭");
                EditorGUI.openSettings(player, table);
                return;
            case 13:
                table.setBreakBlock(!table.isBreakBlock());
                save(player, table);
                plugin.getMessages().send(player, "command.break-set",
                        "table", table.getName(), "value", table.isBreakBlock() ? "开启" : "关闭");
                EditorGUI.openSettings(player, table);
                return;
            case 14:
                input(player, table, "editor.input-rolls", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        int[] range = ItemUtil.parseRange(value, table.getMinRolls(), table.getMaxRolls());
                        table.setMinRolls(range[0]);
                        table.setMaxRolls(range[1]);
                        save(player, table);
                        plugin.getMessages().send(player, "command.rolls-set",
                                "table", table.getName(),
                                "min", String.valueOf(range[0]),
                                "max", String.valueOf(range[1]));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 15:
                input(player, table, "editor.input-searchtime", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        double seconds = Text.parseDouble(value, -999);
                        if (seconds == -999 || seconds < -1) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openSettings(player, table);
                            return;
                        }
                        table.setSearchMillis((long) (seconds * 1000.0D));
                        save(player, table);
                        plugin.getMessages().send(player, "command.searchtime-set",
                                "table", table.getName(), "time", String.valueOf(seconds));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 16:
                input(player, table, "editor.input-cost", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        double amount = Text.parseDouble(value, -1);
                        if (amount < 0) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openSettings(player, table);
                            return;
                        }
                        table.setCost(amount);
                        save(player, table);
                        plugin.getMessages().send(player, "command.cost-set",
                                "table", table.getName(), "amount", String.valueOf(amount));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 20:
                input(player, table, "editor.input-money", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        double amount = Text.parseDouble(value, -1);
                        if (amount < 0) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openSettings(player, table);
                            return;
                        }
                        table.setMoney(amount);
                        save(player, table);
                        plugin.getMessages().send(player, "command.money-set",
                                "table", table.getName(), "amount", String.valueOf(amount));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 21:
                input(player, table, "editor.input-exp", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        int amount = Text.parseInt(value, -1);
                        if (amount < 0) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openSettings(player, table);
                            return;
                        }
                        table.setExp(amount);
                        save(player, table);
                        plugin.getMessages().send(player, "command.exp-set",
                                "table", table.getName(), "amount", String.valueOf(amount));
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 22:
                input(player, table, "editor.input-permission", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        String permission = value.equalsIgnoreCase("none") ? "" : value.trim();
                        table.setPermission(permission);
                        save(player, table);
                        plugin.getMessages().send(player, "command.permission-set",
                                "table", table.getName(), "value", permission.isEmpty() ? "无" : permission);
                        EditorGUI.openSettings(player, table);
                    }
                });
                return;
            case 23:
                manageList(player, table, "conditions");
                return;
            case 24:
                manageList(player, table, "commands");
                return;
            case 25:
                manageList(player, table, "collections");
                return;
            case 26:
                EditorGUI.openMain(player, table, 0);
                return;
            default:
        }
    }

    /** 管理条件 / 命令 / 子奖池列表 */
    private void manageList(final Player player, final LootTable table, final String type) {
        List<String> list = type.equals("conditions") ? table.getConditions()
                : type.equals("commands") ? table.getCommands() : table.getCollections();
        StringBuilder builder = new StringBuilder();
        builder.append(Text.color("&8&m----------&r &b" + type + " &8&m----------\n"));
        if (list.isEmpty()) {
            builder.append(Text.color("&7当前为空\n"));
        } else {
            for (int i = 0; i < list.size(); i++) {
                builder.append(Text.color("&e" + (i + 1) + ". &f" + list.get(i) + "\n"));
            }
        }
        builder.append(Text.color("&7输入内容添加；输入 &cremove:序号 &7删除；输入 &cclear &7清空"));
        player.sendMessage(builder.toString());
        plugin.getChatInput().request(player, table, Text.color("&e请输入："), new Consumer<String>() {
            @Override
            public void accept(String value) {
                String clean = value == null ? "" : value.trim();
                List<String> target = type.equals("conditions") ? table.getConditions()
                        : type.equals("commands") ? table.getCommands() : table.getCollections();
                if (clean.equalsIgnoreCase("clear")) {
                    target.clear();
                    save(player, table);
                    plugin.getMessages().send(player, "editor.input-cancelled");
                    EditorGUI.openSettings(player, table);
                    return;
                }
                if (clean.toLowerCase(Locale.ROOT).startsWith("remove:")) {
                    int index = Text.parseInt(clean.substring(7).trim(), -1) - 1;
                    if (index >= 0 && index < target.size()) {
                        target.remove(index);
                        save(player, table);
                        plugin.getMessages().send(player, "command.condition-removed",
                                "index", String.valueOf(index + 1));
                    } else {
                        plugin.getMessages().send(player, "editor.input-invalid");
                    }
                    EditorGUI.openSettings(player, table);
                    return;
                }
                if (clean.isEmpty()) {
                    plugin.getMessages().send(player, "editor.input-invalid");
                    EditorGUI.openSettings(player, table);
                    return;
                }
                if (type.equals("collections")) {
                    if (clean.equalsIgnoreCase(table.getName())) {
                        plugin.getMessages().send(player, "command.collection-self");
                        EditorGUI.openSettings(player, table);
                        return;
                    }
                    if (!plugin.getLootManager().exists(clean)) {
                        plugin.getMessages().send(player, "command.not-found", "table", clean);
                        EditorGUI.openSettings(player, table);
                        return;
                    }
                    if (!table.addCollection(clean)) {
                        plugin.getMessages().send(player, "editor.input-invalid");
                        EditorGUI.openSettings(player, table);
                        return;
                    }
                    save(player, table);
                    plugin.getMessages().send(player, "command.collection-added", "table", clean);
                } else if (type.equals("conditions")) {
                    if (!table.addCondition(clean)) {
                        plugin.getMessages().send(player, "editor.input-invalid");
                        EditorGUI.openSettings(player, table);
                        return;
                    }
                    save(player, table);
                    plugin.getMessages().send(player, "command.condition-added", "condition", clean);
                } else {
                    if (!table.addCommandValue(clean)) {
                        plugin.getMessages().send(player, "editor.input-invalid");
                        EditorGUI.openSettings(player, table);
                        return;
                    }
                    save(player, table);
                    plugin.getMessages().send(player, "command.cmd-added", "command", clean);
                }
                EditorGUI.openSettings(player, table);
            }
        });
    }

    // ============================================================
    //  条目界面
    // ============================================================

    private void handleEntry(final Player player, final LootTable table, final int index,
                             int slot, InventoryClickEvent event) {
        final LootEntry entry = table.getEntry(index);
        if (entry == null) {
            EditorGUI.openMain(player, table, 0);
            return;
        }
        switch (slot) {
            case 10:
                input(player, table, "editor.input-weight", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        double weight = Text.parseDouble(value, -1);
                        if (weight <= 0) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openEntry(player, table, index);
                            return;
                        }
                        entry.setWeight(weight);
                        save(player, table);
                        EditorGUI.openEntry(player, table, index);
                    }
                });
                return;
            case 11:
                input(player, table, "editor.input-chance", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        double chance = Text.parseDouble(value, -1);
                        if (chance < 0 || chance > 100) {
                            plugin.getMessages().send(player, "editor.input-invalid");
                            EditorGUI.openEntry(player, table, index);
                            return;
                        }
                        entry.setChance(chance);
                        save(player, table);
                        EditorGUI.openEntry(player, table, index);
                    }
                });
                return;
            case 12:
                input(player, table, "editor.input-amount", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        int[] range = ItemUtil.parseRange(value, entry.getMinAmount(), entry.getMaxAmount());
                        entry.setMinAmount(range[0]);
                        entry.setMaxAmount(range[1]);
                        save(player, table);
                        EditorGUI.openEntry(player, table, index);
                    }
                });
                return;
            case 13:
                entry.setRarity(LootEntry.Rarity.next(entry.getRarity()));
                save(player, table);
                EditorGUI.openEntry(player, table, index);
                return;
            case 14:
                entry.setAutoEnchant(!entry.isAutoEnchant());
                save(player, table);
                EditorGUI.openEntry(player, table, index);
                return;
            case 15:
                input(player, table, "editor.input-name", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        entry.setDisplayName(value.equalsIgnoreCase("none") ? "" : value);
                        save(player, table);
                        EditorGUI.openEntry(player, table, index);
                    }
                });
                return;
            case 16:
                input(player, table, "editor.input-lore", new Consumer<String>() {
                    @Override
                    public void accept(String value) {
                        List<String> lore = new ArrayList<String>();
                        if (!value.equalsIgnoreCase("none")) {
                            for (String line : value.split("\\|")) {
                                lore.add(line.trim());
                            }
                        }
                        entry.setLore(lore);
                        save(player, table);
                        EditorGUI.openEntry(player, table, index);
                    }
                });
                return;
            case 22:
                table.removeEntry(index);
                save(player, table);
                EditorGUI.openMain(player, table, 0);
                return;
            case 26:
                EditorGUI.openMain(player, table, 0);
                return;
            default:
        }
    }

    // ============================================================
    //  工具
    // ============================================================

    private void input(Player player, LootTable table, String path, Consumer<String> callback) {
        chatInput.request(player, table, plugin.getMessages().get(path), callback);
    }

    private void save(final Player player, final LootTable table) {
        // P0-02：GUI 保存一律异步原子写；失败通过主线程回调明确提示，不能在事件线程写盘。
        plugin.getLootManager().saveAsync(table, new java.util.function.Consumer<Boolean>() {
            @Override
            public void accept(final Boolean ok) {
                if (Boolean.TRUE.equals(ok)) {
                    return;
                }
                Runnable feedback = new Runnable() {
                    @Override
                    public void run() {
                        if (player != null && player.isOnline()) {
                            plugin.getMessages().send(player, "editor.save-failed");
                        }
                    }
                };
                try {
                    if (com.xrsearch.compat.Compat.isFolia()) {
                        com.xrsearch.compat.Scheduler.runFor(player, feedback);
                    } else {
                        com.xrsearch.compat.Scheduler.run(feedback);
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/gui/GuiListener.java:580", t);
                    // 玩家离线/关服阶段不能影响保存失败状态
                }
            }
        });
    }

}
