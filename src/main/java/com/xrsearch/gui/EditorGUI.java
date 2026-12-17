package com.xrsearch.gui;

import com.xrsearch.XrSearch;
import com.xrsearch.loot.LootEntry;
import com.xrsearch.loot.LootTable;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import com.xrsearch.compat.Compat;
import org.bukkit.inventory.meta.ItemMeta;

/**
 * 可视化编辑器。
 * <p>
 * 全部操作都可以在游戏内完成，不需要手动改配置文件：
 * <ul>
 *   <li>/xrs edit &lt;表&gt; 打开主界面</li>
 *   <li>主界面左侧是条目列表，可增删改、复制</li>
 *   <li>主界面下方的按钮可以修改冷却、模式、花费等</li>
 * </ul>
 */
public final class EditorGUI {

    private static final int PAGE_SIZE = 45;

    private EditorGUI() {
    }

    /** 打开主界面 */
    public static void openMain(Player player, LootTable table, int page) {
        if (!ensureCurrent(player, table)) {
            return;
        }
        int maxPage = Math.max(0, (table.getEntries().size() - 1) / PAGE_SIZE);
        int current = Math.max(0, Math.min(page, maxPage));
        EditorHolder holder = new EditorHolder(table, EditorHolder.Type.MAIN, -1, current);
        Inventory inventory = Bukkit.createInventory(holder, 54,
                Text.color("&8战利品表 · &f" + Text.clipPlain(table.plainName(), 20)));
        holder.setInventory(inventory);

        ItemStack filler = ItemUtil.glassPane("GRAY", " ");
        for (int i = 0; i < 54; i++) {
            inventory.setItem(i, filler);
        }

        int start = current * PAGE_SIZE;
        for (int i = 0; i < PAGE_SIZE; i++) {
            int index = start + i;
            if (index >= table.getEntries().size()) {
                break;
            }
            inventory.setItem(i, buildEntryIcon(table, index));
        }

        // 添加按钮
        ItemStack inHand = Compat.getItemInMainHand(player);
        if (!ItemUtil.isAir(inHand)) {
            inventory.setItem(45, ItemUtil.guiItem(MaterialCompat.firstOf("EMERALD", "EMERALD"),
                    "&a&l添加手持物品",
                    "&7物品: &f" + ItemUtil.displayNameWithAmount(inHand),
                    "&7点击把主手物品加入战利品表"));
        } else {
            inventory.setItem(45, ItemUtil.guiItem(MaterialCompat.firstOf("BARRIER", "BARRIER"),
                    "&c&l添加战利品",
                    "&7请先把物品拿在主手，再点击这里",
                    "&7也可以用 &e/xrs add <表> hand"));
        }

        if (current > 0) {
            inventory.setItem(46, ItemUtil.guiItem(MaterialCompat.firstOf("ARROW", "ARROW"),
                    "&e上一页", "&7第 " + current + " 页"));
        }
        if (current < maxPage) {
            inventory.setItem(47, ItemUtil.guiItem(MaterialCompat.firstOf("ARROW", "ARROW"),
                    "&e下一页", "&7第 " + (current + 2) + " 页"));
        }
        inventory.setItem(48, ItemUtil.guiItem(MaterialCompat.firstOf("REDSTONE_COMPARATOR", "COMPARATOR"),
                "&b&l表格设置",
                "&7冷却、模式、花费、权限",
                "&7条件、命令、子奖池"));
        inventory.setItem(49, ItemUtil.guiItem(MaterialCompat.firstOf("BOOK", "BOOK"),
                "&f&l" + table.plainName(),
                "&7条目数量: &f" + table.getEntries().size(),
                "&7冷却时间: &f" + Text.formatTime(table.getResetMillis()),
                "&7模式: &f" + (table.isGlobal() ? "全局共享" : "个人独立"),
                "&7搜刮耗时: &f" + (table.getSearchMillis() < 0 ? "默认" : table.getSearchMillis() / 1000.0 + " 秒"),
                "&7绑定数量: &f" + plugin().getSearchManager().countByTable(table.getName())));
        inventory.setItem(53, ItemUtil.guiItem(MaterialCompat.firstOf("BARRIER", "BARRIER"),
                "&c&l关闭", "&7点击关闭编辑器"));

        player.openInventory(inventory);
    }

    /** 构建单个条目的图标 */
    private static ItemStack buildEntryIcon(LootTable table, int index) {
        LootEntry entry = table.getEntry(index);
        if (entry == null) {
            return ItemUtil.glassPane("GRAY", " ");
        }
        ItemStack icon;
        ItemStack displayItem = entry.getDisplayItem();
        if (displayItem != null) {
            icon = displayItem.clone();
            icon.setAmount(1);
        } else {
            icon = ItemUtil.guiItem(MaterialCompat.firstOf("PAPER", "PAPER"),
                    "&f" + entry.describe());
        }
        ItemMeta meta = icon.getItemMeta();
        if (meta == null) {
            meta = Bukkit.getItemFactory().getItemMeta(icon.getType());
        }
        if (meta != null) {
            List<String> lore = new ArrayList<String>();
            lore.add(Text.color("&8序号: #" + (index + 1)));
            lore.add(Text.color("&8" + entry.describe()));
            lore.add("");
            lore.add(Text.color("&7权重: &f" + entry.getWeight()));
            lore.add(Text.color("&7概率: &f" + entry.getChance() + "%"));
            lore.add(Text.color("&7数量: &f" + entry.getMinAmount() + " ~ " + entry.getMaxAmount()));
            lore.add(Text.color("&7稀有度: " + LootEntry.Rarity.colored(entry.getRarity())));
            lore.add(Text.color("&7自动附魔: &f" + (entry.isAutoEnchant() ? "是" : "否")));
            if (entry.getPermission() != null && !entry.getPermission().isEmpty()) {
                lore.add(Text.color("&7权限: &f" + entry.getPermission()));
            }
            lore.add("");
            lore.add(Text.color("&e左键 &7编辑"));
            lore.add(Text.color("&c右键 &7删除"));
            lore.add(Text.color("&bShift+左键 &7复制"));
            meta.setLore(lore);
            if (meta.hasDisplayName()) {
                // 保留原名称
            } else {
                meta.setDisplayName(Text.color(LootEntry.Rarity.color(entry.getRarity())
                        + ItemUtil.displayName(icon)));
            }
            icon.setItemMeta(meta);
        }
        return icon;
    }

    /** 打开设置界面（27 格） */
    public static void openSettings(Player player, LootTable table) {
        if (!ensureCurrent(player, table)) {
            return;
        }
        EditorHolder holder = new EditorHolder(table, EditorHolder.Type.SETTINGS, -1, 0);
        Inventory inventory = Bukkit.createInventory(holder, 27,
                Text.color("&8表格设置 · &f" + Text.clipPlain(table.plainName(), 20)));
        holder.setInventory(inventory);

        ItemStack filler = ItemUtil.glassPane("GRAY", " ");
        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, filler);
        }

        inventory.setItem(10, ItemUtil.guiItem(MaterialCompat.firstOf("CLOCK", "WATCH"),
                "&e冷却时间",
                "&7当前: &f" + Text.formatTime(table.getResetMillis()),
                "&7点击修改"));

        inventory.setItem(11, ItemUtil.guiItem(MaterialCompat.firstOf("ENDER_CHEST", "CHEST"),
                "&e全局 / 个人",
                "&7当前: &f" + (table.isGlobal() ? "全局共享" : "个人独立"),
                "&7全局: 全服共享一份战利品",
                "&7个人: 每位玩家独立生成",
                "&7点击切换"));

        inventory.setItem(12, ItemUtil.guiItem(MaterialCompat.firstOf("HOPPER", "HOPPER"),
                "&e自动拾取",
                "&7当前: &f" + (table.isAutoLoot() ? "开启" : "关闭"),
                "&7开启后搜到的物品直接进背包",
                "&7点击切换"));

        inventory.setItem(13, ItemUtil.guiItem(MaterialCompat.firstOf("TNT", "TNT"),
                "&e搜完消失",
                "&7当前: &f" + (table.isBreakBlock() ? "开启" : "关闭"),
                "&7开启后搜空自动移除方块",
                "&7点击切换"));

        inventory.setItem(14, ItemUtil.guiItem(MaterialCompat.firstOf("CHEST", "CHEST"),
                "&e掉落数量",
                "&7当前: &f" + table.getMinRolls() + " ~ " + table.getMaxRolls(),
                "&7每次搜刮生成多少件战利品",
                "&7点击修改"));

        inventory.setItem(15, ItemUtil.guiItem(MaterialCompat.firstOf("COMPASS", "COMPASS"),
                "&e搜刮耗时",
                "&7当前: &f" + (table.getSearchMillis() < 0 ? "跟随全局" : table.getSearchMillis() / 1000.0 + " 秒"),
                "&7点击修改"));

        inventory.setItem(16, ItemUtil.guiItem(MaterialCompat.firstOf("GOLD_INGOT", "GOLD_INGOT"),
                "&e开启花费",
                "&7当前: &f" + table.getCost(),
                "&7需要 Vault 经济",
                "&7点击修改"));

        inventory.setItem(20, ItemUtil.guiItem(MaterialCompat.firstOf("GOLD_NUGGET", "GOLD_NUGGET"),
                "&e金钱奖励",
                "&7当前: &f" + table.getMoney(),
                "&7每次搜刮额外获得的金钱",
                "&7点击修改"));

        inventory.setItem(21, ItemUtil.guiItem(MaterialCompat.firstOf("EXP_BOTTLE", "EXPERIENCE_BOTTLE"),
                "&e经验奖励",
                "&7当前: &f" + table.getExp(),
                "&7点击修改"));

        inventory.setItem(22, ItemUtil.guiItem(MaterialCompat.firstOf("PAPER", "PAPER"),
                "&e权限要求",
                "&7当前: &f" + (table.getPermission().isEmpty() ? "无" : table.getPermission()),
                "&7点击修改"));

        inventory.setItem(23, ItemUtil.guiItem(MaterialCompat.firstOf("REDSTONE_COMPARATOR", "COMPARATOR"),
                "&e开启条件",
                "&7当前数量: &f" + table.getConditions().size(),
                "&7例如: permission:xxx / world:world / time:night",
                "&7点击管理"));

        inventory.setItem(24, ItemUtil.guiItem(MaterialCompat.firstOf("COMMAND_BLOCK", "COMMAND"),
                "&e命令奖励",
                "&7当前数量: &f" + table.getCommands().size(),
                "&7搜刮完成时执行的控制台命令",
                "&7点击管理"));

        inventory.setItem(25, ItemUtil.guiItem(MaterialCompat.firstOf("BOOKSHELF", "BOOKSHELF"),
                "&e子奖池",
                "&7当前数量: &f" + table.getCollections().size(),
                "&7按概率抽取其它战利品表",
                "&7点击管理"));

        inventory.setItem(26, ItemUtil.guiItem(MaterialCompat.firstOf("ARROW", "ARROW"),
                "&c&l返回", "&7回到条目列表"));

        player.openInventory(inventory);
    }

    /** 打开单条战利品编辑界面（27 格） */
    public static void openEntry(Player player, LootTable table, int index) {
        if (!ensureCurrent(player, table)) {
            return;
        }
        LootEntry entry = table.getEntry(index);
        if (entry == null) {
            openMain(player, table, 0);
            return;
        }
        EditorHolder holder = new EditorHolder(table, EditorHolder.Type.ENTRY, index, 0);
        Inventory inventory = Bukkit.createInventory(holder, 27,
                Text.color("&8编辑条目 #" + Text.clipPlain(String.valueOf(index + 1), 8)));
        holder.setInventory(inventory);

        ItemStack filler = ItemUtil.glassPane("GRAY", " ");
        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, filler);
        }

        ItemStack display;
        ItemStack displayItem = entry.getDisplayItem();
        if (displayItem != null) {
            display = displayItem.clone();
            display.setAmount(1);
        } else {
            display = ItemUtil.guiItem(MaterialCompat.firstOf("PAPER", "PAPER"), "&f" + entry.describe());
        }
        ItemMeta displayMeta = display.getItemMeta();
        if (displayMeta != null) {
            List<String> lore = new ArrayList<String>();
            lore.add(Text.color("&8" + entry.describe()));
            lore.add(Text.color("&7权重: &f" + entry.getWeight()));
            lore.add(Text.color("&7概率: &f" + entry.getChance() + "%"));
            lore.add(Text.color("&7数量: &f" + entry.getMinAmount() + " ~ " + entry.getMaxAmount()));
            displayMeta.setLore(lore);
            display.setItemMeta(displayMeta);
        }
        inventory.setItem(4, display);

        inventory.setItem(10, ItemUtil.guiItem(MaterialCompat.firstOf("IRON_INGOT", "IRON_INGOT"),
                "&e权重", "&7当前: &f" + entry.getWeight(),
                "&7权重越高越容易被抽中", "&7点击修改"));
        inventory.setItem(11, ItemUtil.guiItem(MaterialCompat.firstOf("FEATHER", "FEATHER"),
                "&e概率", "&7当前: &f" + entry.getChance() + "%",
                "&7先按概率判定，再按权重抽取", "&7点击修改"));
        inventory.setItem(12, ItemUtil.guiItem(MaterialCompat.firstOf("CHEST", "CHEST"),
                "&e数量范围",
                "&7当前: &f" + entry.getMinAmount() + " ~ " + entry.getMaxAmount(),
                "&7点击修改"));
        inventory.setItem(13, ItemUtil.guiItem(MaterialCompat.firstOf("NETHER_STAR", "NETHER_STAR"),
                "&e稀有度",
                "&7当前: " + LootEntry.Rarity.colored(entry.getRarity()),
                "&7点击切换"));
        inventory.setItem(14, ItemUtil.guiItem(MaterialCompat.firstOf("ENCHANTED_BOOK", "ENCHANTED_BOOK"),
                "&e自动附魔",
                "&7当前: &f" + (entry.isAutoEnchant() ? "开启" : "关闭"),
                "&7随机附加 1~3 个附魔", "&7点击切换"));
        inventory.setItem(15, ItemUtil.guiItem(MaterialCompat.firstOf("NAME_TAG", "NAME_TAG"),
                "&e自定义名称",
                "&7当前: &f" + (entry.getDisplayName().isEmpty() ? "无" : entry.getDisplayName()),
                "&7支持 & 颜色与 %player%", "&7点击修改"));
        inventory.setItem(16, ItemUtil.guiItem(MaterialCompat.firstOf("WRITABLE_BOOK", "BOOK_AND_QUILL"),
                "&e自定义描述",
                "&7当前行数: &f" + entry.getLore().size(),
                "&7多行用 | 分隔", "&7点击修改"));

        inventory.setItem(22, ItemUtil.guiItem(MaterialCompat.firstOf("BARRIER", "BARRIER"),
                "&c&l删除条目", "&7点击删除这一条"));
        inventory.setItem(26, ItemUtil.guiItem(MaterialCompat.firstOf("ARROW", "ARROW"),
                "&c&l返回", "&7回到条目列表"));

        player.openInventory(inventory);
    }

    private static XrSearch plugin() {
        return XrSearch.getInstance();
    }

    /** 表对象已被 reload/网页保存替换时，关闭旧界面，避免旧引用覆盖新配置 */
    private static boolean ensureCurrent(Player player, LootTable table) {
        XrSearch instance = plugin();
        if (player != null && !GuiListener.hasEditPermission(player)) {
            player.closeInventory();
            if (instance != null) {
                instance.getMessages().send(player, "general.no-permission");
            }
            return false;
        }
        if (instance == null || !instance.getLootManager().isCurrent(table)) {
            if (player != null) {
                player.closeInventory();
                if (instance != null) {
                    instance.getMessages().send(player, "editor.expired");
                }
            }
            return false;
        }
        return true;
    }
}
