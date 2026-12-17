package com.xrsearch.command;

import com.xrsearch.XrSearch;
import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.Messages;
import com.xrsearch.loot.LootEntry;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import com.xrsearch.gui.EditorGUI;
import com.xrsearch.web.WebEditorServer;
import com.xrsearch.hook.CraftEngineHook;

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
class TableCommandModule extends CommandModuleSupport {
    TableCommandModule(XrSearchContext plugin, XrCommand owner) {
        super(plugin, owner);
    }

    public void list(CommandSender sender, String[] args, String sub) {
        listTables(sender);
        return;
    }


    public void create(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        String name = args[1];
        if (plugin.getLootManager().exists(name)) {
            messages.send(sender, "command.exists", "table", name);
            return;
        }
        LootTable table = plugin.getLootManager().create(name);
        if (table == null) {
            messages.send(sender, "command.exists", "table", name);
            return;
        }
        messages.send(sender, "command.created", "table", table.getName());
        return;
    }


    public void renameOrCopy(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 3) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable source = plugin.getLootManager().getTable(args[1]);
        if (source == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        String target = LootTable.safeName(args[2]);
        if (plugin.getLootManager().exists(target)) {
            messages.send(sender, "command.exists", "table", target);
            return;
        }
        if (sub.equals("copy")) {
            if (!plugin.getLootManager().copy(source.getName(), target)) {
                messages.send(sender, "command.copy-failed", "table", target);
                return;
            }
            messages.send(sender, "command.copied", "source", source.getName(), "table", target);
            return;
        }
        String oldName = source.getName();
        if (!plugin.getLootManager().rename(oldName, target)) {
            messages.send(sender, "command.rename-failed", "table", oldName);
            return;
        }
        int points = plugin.getSearchManager().renameTable(oldName, target);
        int collections = plugin.getLootManager().renameCollectionReferences(oldName, target);
        messages.send(sender, "command.renamed", "old", oldName, "table", target);
        if (points > 0 || collections > 0) {
            messages.send(sender, "command.renamed-references",
                    "points", String.valueOf(points), "collections", String.valueOf(collections));
        }
        // 旧版 config.yml 里可能还写着旧表名，不能静默改配置；这里明确提醒。
        messages.send(sender, "command.rename-config-hint", new String[0]);
        return;
    }


    public void delete(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        // 删表会移除点位绑定并让进行中的会话失去冷却写入目标；
        // 这里不仅检查 active，还持有开始新会话的写锁，堵住“检查后刚开箱”的并发窗口。
        if (!plugin.getSearchManager().beginTableDelete(table.getName())) {
            messages.send(sender, "command.delete-busy");
            return;
        }
        try {
            // 闸门内再取一次，覆盖等待写锁期间另一条命令已经完成删除的情况。
            LootTable current = plugin.getLootManager().getTable(args[1]);
            if (current == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return;
            }
            // 先解绑引用再删文件：若删除文件失败，留下的是可重新绑定的表，
            // 而不是一堆仍指向已消失表的点位。
            int unlinked = plugin.getSearchManager().unlinkTable(current.getName());
            if (!plugin.getLootManager().delete(current.getName())) {
                messages.send(sender, "command.delete-failed", "table", current.getName());
                return;
            }
            messages.send(sender, "command.deleted", "table", current.getName());
            if (unlinked > 0) {
                messages.send(sender, "command.unlinked", new String[0]);
            }
            return;
        } finally {
            plugin.getSearchManager().endTableDelete();
        }
    }


    public void info(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        showInfo(sender, args[1]);
        return;
    }


    public void edit(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (!(sender instanceof Player)) {
            messages.send(sender, "general.player-only");
            return;
        }
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        final Player editorPlayer = (Player) sender;
        final LootTable editorTable = table;
        runOnPlayerThread(editorPlayer, new Runnable() {
            @Override
            public void run() {
                EditorGUI.openMain(editorPlayer, editorTable, 0);
            }
        });
        return;
    }


    public void editor(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        WebEditorServer editor = plugin.getWebEditor();
        String url = editor == null ? null : editor.authenticatedUrl();
        if (url == null) {
            messages.send(sender, "command.editor-disabled");
            return;
        }
        messages.send(sender, "command.editor-url", "url", url);
        return;
    }


    public void add(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (sender instanceof Player) {
            final Player addPlayer = (Player) sender;
            // hand/CE 预览会读取主手物品；Folia 必须回到玩家区域线程执行。
            runOnPlayerThread(addPlayer, new Runnable() {
                @Override
                public void run() {
                    if (addPlayer.isOnline()) {
                        handleAdd(addPlayer, addPlayer, args);
                    }
                }
            });
        } else if (args.length >= 3 && isConsoleAddKind(args[2])) {
            // 控制台可以添加 money/exp/command/message/item；hand 与 CE 预览必须由玩家执行
            handleAdd(sender, null, args);
        } else {
            messages.send(sender, "general.player-only");
        }
        return;
    }


    public void remove(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 3) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        int index = Text.parseInt(args[2], -1);
        if (index < 1 || index > table.getEntries().size()) {
            messages.send(sender, "command.entry-index-invalid", "input", args[2]);
            return;
        }
        table.removeEntry(index - 1);
        plugin.getLootManager().save(table);
        messages.send(sender, "command.entry-removed", "index", String.valueOf(index));
        return;
    }


    public void setting(CommandSender sender, String[] args, String sub) {
        handleSetting(sender, sub, args);
        return;
    }


    public void toggle(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        if (sub.equals("global")) {
            boolean value = args.length >= 3 ? parseBoolean(args[2], table.isGlobal()) : !table.isGlobal();
            if (args.length >= 3 && !isBoolean(args[2])) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setGlobal(value);
            messages.send(sender, "command.global-set", "table", table.getName(),
                    "value", table.isGlobal() ? "全局共享" : "个人独立");
        } else if (sub.equals("autoloot")) {
            boolean value = args.length >= 3 ? parseBoolean(args[2], table.isAutoLoot()) : !table.isAutoLoot();
            if (args.length >= 3 && !isBoolean(args[2])) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setAutoLoot(value);
            messages.send(sender, "command.autoloot-set", "table", table.getName(),
                    "value", table.isAutoLoot() ? "开启" : "关闭");
        } else if (sub.equals("round")) {
            boolean value = args.length >= 3 ? parseBoolean(args[2], table.isRoundDown()) : !table.isRoundDown();
            if (args.length >= 3 && !isBoolean(args[2])) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setRoundDown(value);
            messages.send(sender, "command.round-set", "table", table.getName(),
                    "value", table.isRoundDown() ? "开启" : "关闭");
        } else {
            boolean value = args.length >= 3 ? parseBoolean(args[2], table.isBreakBlock()) : !table.isBreakBlock();
            if (args.length >= 3 && !isBoolean(args[2])) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setBreakBlock(value);
            messages.send(sender, "command.break-set", "table", table.getName(),
                    "value", table.isBreakBlock() ? "开启" : "关闭");
        }
        plugin.getLootManager().save(table);
        return;
    }


    public void listEdit(CommandSender sender, String[] args, String sub) {
        handleList(sender, sub, args);
        return;
    }


    public void tier(CommandSender sender, String[] args, String sub) {
        handleTier(sender, args);
        return;
    }


    private void listTables(CommandSender sender) {
        Messages messages = plugin.getMessages();
        List<LootTable> tables = new ArrayList<LootTable>(plugin.getLootManager().getTables());
        // 表存放在并发容器里，遍历顺序随机；按名字排序保证每次输出一致，便于对比与截图。
        Collections.sort(tables, XrCommand.TABLE_NAME_ORDER);
        messages.sendRaw(sender, "command.list-header", "count", String.valueOf(tables.size()));
        if (tables.isEmpty()) {
            messages.send(sender, "command.list-empty");
            return;
        }
        for (LootTable table : tables) {
            messages.sendRaw(sender, "command.list-line",
                    "table", table.getName(),
                    "display", table.coloredName(),
                    "entries", String.valueOf(table.getEntries().size()),
                    "time", Text.formatTime(table.getResetMillis()));
        }
    }

    private void showInfo(CommandSender sender, String name) {
        LootTable table = plugin.getLootManager().getTable(name);
        Messages messages = plugin.getMessages();
        if (table == null) {
            messages.send(sender, "command.not-found", "table", name);
            return;
        }
        messages.sendRaw(sender, "command.info-header", "display", table.coloredName());
        sendInfoLine(sender, "表名", table.getName());
        sendInfoLine(sender, "显示名", table.coloredName());
        sendInfoLine(sender, "状态", table.isEnabled() ? "启用" : "禁用");
        sendInfoLine(sender, "冷却", Text.formatTime(table.getResetMillis()));
        sendInfoLine(sender, "模式", table.isGlobal() ? "全局共享" : "个人独立");
        sendInfoLine(sender, "自动拾取", table.isAutoLoot() ? "是" : "否");
        sendInfoLine(sender, "搜完消失", table.isBreakBlock() ? "是" : "否");
        sendInfoLine(sender, "掉落数量", table.getMinRolls() + " ~ " + table.getMaxRolls());
        sendInfoLine(sender, "搜刮耗时", table.getSearchMillis() < 0 ? "跟随全局" : (table.getSearchMillis() / 1000.0) + " 秒");
        sendInfoLine(sender, "花费", String.valueOf(table.getCost()));
        sendInfoLine(sender, "金钱奖励", String.valueOf(table.getMoney()));
        sendInfoLine(sender, "经验奖励", String.valueOf(table.getExp()));
        sendInfoLine(sender, "权限", table.getPermission().isEmpty() ? "无" : table.getPermission());
        sendInfoLine(sender, "条目数量", String.valueOf(table.getEntries().size()));
        sendInfoLine(sender, "子奖池", table.getCollections().isEmpty() ? "无" : table.getCollections().toString());
        sendInfoLine(sender, "条件", table.getConditions().isEmpty() ? "无" : table.getConditions().toString());
        sendInfoLine(sender, "绑定数量", String.valueOf(plugin.getSearchManager().countByTable(table.getName())));
        for (int i = 0; i < table.getEntries().size(); i++) {
            LootEntry entry = table.getEntry(i);
            messages.sendRaw(sender, "command.info-line",
                    "key", " #" + (i + 1),
                    "value", entry.describe() + " &8(权重 " + entry.getWeight() + ", 概率 "
                            + entry.getChance() + "%, 数量 " + entry.getMinAmount() + "-" + entry.getMaxAmount() + ")");
        }
    }


    private boolean isConsoleAddKind(String kind) {
        return kind.equalsIgnoreCase("money") || kind.equalsIgnoreCase("exp")
                || kind.equalsIgnoreCase("command") || kind.equalsIgnoreCase("message")
                || kind.equalsIgnoreCase("item");
    }

    private void handleAdd(CommandSender sender, Player player, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 3) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        // 语雀 Wiki 的 /loot add money|exp|command|message ... 写法；
        // 旧写法 /xrs money、/xrs command 仍保留。
        if (args.length >= 4 && (args[2].equalsIgnoreCase("money") || args[2].equalsIgnoreCase("exp"))) {
            if (args[2].equalsIgnoreCase("money")) {
                double value = Text.parseDouble(args[3], -1);
                if (value < 0) {
                    messages.send(sender, "general.invalid-number", "input", args[3]);
                    return;
                }
                table.setMoney(value);
                messages.send(sender, "command.money-set", "table", table.getName(),
                        "amount", String.valueOf(value));
            } else {
                int value = Text.parseInt(args[3], -1);
                if (value < 0) {
                    messages.send(sender, "general.invalid-number", "input", args[3]);
                    return;
                }
                table.setExp(value);
                messages.send(sender, "command.exp-set", "table", table.getName(),
                        "amount", String.valueOf(value));
            }
            plugin.getLootManager().save(table);
            return;
        }
        if (args.length >= 4 && args[2].equalsIgnoreCase("command")) {
            String command = Text.join(args, " ", 3).trim();
            if (!table.addCommandValue(command)) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            plugin.getLootManager().save(table);
            messages.send(sender, "command.cmd-added", "command", command);
            return;
        }
        if (args.length >= 4 && args[2].equalsIgnoreCase("message")) {
            String message = Text.join(args, " ", 3).trim();
            if (!table.addMessage(message)) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            plugin.getLootManager().save(table);
            messages.send(sender, "command.message-added", "message", message);
            return;
        }
        if (table.isFull()) {
            messages.send(sender, "command.table-full", "max", String.valueOf(LootTable.MAX_ENTRIES));
            return;
        }
        if (args[2].equalsIgnoreCase("hand")) {
            if (player == null) {
                messages.send(sender, "general.player-only");
                return;
            }
            ItemStack hand = Compat.getItemInMainHand(player);
            if (ItemUtil.isAir(hand)) {
                messages.send(sender, "command.entry-empty-hand");
                return;
            }
            LootEntry entry = new LootEntry(hand.clone());
            String ceItem = CraftEngineHook.getCustomItemId(hand);
            if (ceItem != null) {
                // CE 自定义物品的完整数据在 NBT 里，配置只存 ID，重载后仍能正确还原
                entry.setCraftEngineItem(ceItem);
            }
            entry.setWeight(args.length > 3 ? Text.parseDouble(args[3], 10.0D) : 10.0D);
            entry.setChance(100.0D);
            entry.setMinAmount(hand.getAmount());
            entry.setMaxAmount(hand.getAmount());
            table.addEntry(entry);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.entry-added",
                    "index", String.valueOf(table.getEntries().size()),
                    "item", ItemUtil.displayNameWithAmount(hand));
            return;
        }
        if (args[2].equalsIgnoreCase("ce") || args[2].equalsIgnoreCase("craftengine")) {
            if (player == null) {
                messages.send(sender, "general.player-only");
                return;
            }
            if (args.length < 4) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            String id = args[3].trim();
            ItemStack preview = CraftEngineHook.createItem(id, 1, player);
            if (preview == null) {
                messages.send(sender, "command.entry-invalid-item", "input", id);
                return;
            }
            int previewLimit = 64;
            try {
                previewLimit = Math.max(1, Math.min(64, preview.getMaxStackSize()));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/command/TableCommandModule.java:490", t);
                previewLimit = 64;
            }
            int amount = args.length > 4
                    ? Math.max(1, Math.min(previewLimit, Text.parseInt(args[4], 1))) : 1;
            double weight = args.length > 5 ? Text.parseDouble(args[5], 10.0D) : 10.0D;
            LootEntry entry = new LootEntry(preview);
            entry.setCraftEngineItem(id);
            entry.setWeight(weight);
            entry.setChance(100.0D);
            entry.setMinAmount(amount);
            entry.setMaxAmount(amount);
            table.addEntry(entry);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.entry-added",
                    "index", String.valueOf(table.getEntries().size()),
                    "item", "CraftEngine " + id + " x" + amount);
            return;
        }
        if (args[2].equalsIgnoreCase("item")) {
            if (args.length < 4) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            Material material = MaterialCompat.match(args[3]);
            if (material == null || material == Material.AIR) {
                messages.send(sender, "command.entry-invalid-item", "input", args[3]);
                return;
            }
            int stackLimit = 64;
            try {
                stackLimit = Math.max(1, Math.min(64, material.getMaxStackSize()));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/command/TableCommandModule.java:522", t);
                stackLimit = 64;
            }
            int amount = args.length > 4
                    ? Math.max(1, Math.min(stackLimit, Text.parseInt(args[4], 1))) : 1;
            double weight = args.length > 5 ? Text.parseDouble(args[5], 10.0D) : 10.0D;
            short data = MaterialCompat.dataOf(args[3]);
            ItemStack item;
            try {
                item = Compat.isAtLeast(13) ? new ItemStack(material, amount) : new ItemStack(material, amount, data);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/command/TableCommandModule.java:532", t);
                item = new ItemStack(material, amount);
            }
            LootEntry entry = new LootEntry(item);
            entry.setWeight(weight);
            entry.setChance(100.0D);
            entry.setMinAmount(amount);
            entry.setMaxAmount(amount);
            table.addEntry(entry);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.entry-added",
                    "index", String.valueOf(table.getEntries().size()),
                    "item", ItemUtil.displayNameWithAmount(item));
            return;
        }
        messages.send(sender, "general.unknown-command");
    }

    private void handleTier(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 4) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        int index = Text.parseInt(args[2], -1);
        if (index < 1 || index > table.getEntries().size()) {
            messages.send(sender, "command.entry-index-invalid", "input", args[2]);
            return;
        }
        LootEntry entry = table.getEntry(index - 1);
        String value = args[3].trim();
        if ("auto".equalsIgnoreCase(value) || "自动".equals(value)) {
            entry.setAutoTier(true);
            messages.send(sender, "command.tier-set", "table", table.getName(),
                    "index", String.valueOf(index), "value", "自动计算");
        } else {
            entry.setAutoTier(false);
            entry.setRarity(value);
            messages.send(sender, "command.tier-set", "table", table.getName(),
                    "index", String.valueOf(index),
                    "value", LootEntry.Rarity.display(entry.getRarity()));
        }
        plugin.getLootManager().save(table);
    }

    private void handleSetting(CommandSender sender, String sub, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 3) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        if (sub.equals("money")) {
            double value = Text.parseDouble(args[2], -1);
            if (value < 0) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setMoney(value);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.money-set", "table", table.getName(), "amount", String.valueOf(value));
            return;
        }
        if (sub.equals("exp")) {
            int value = Text.parseInt(args[2], -1);
            if (value < 0) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setExp(value);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.exp-set", "table", table.getName(), "amount", String.valueOf(value));
            return;
        }
        if (sub.equals("time")) {
            long millis;
            if (args.length >= 6) {
                // 语雀 Wiki：/loot time <表> <天> <时> <分> <秒>
                long days = Text.parseInt(args[2], -1);
                long hours = Text.parseInt(args[3], -1);
                long minutes = Text.parseInt(args[4], -1);
                long seconds = Text.parseInt(args[5], -1);
                if (days < 0 || hours < 0 || minutes < 0 || seconds < 0) {
                    messages.send(sender, "general.invalid-number", "input", Text.join(args, " ", 2));
                    return;
                }
                long totalSeconds = days * 86400L + hours * 3600L + minutes * 60L + seconds;
                millis = totalSeconds <= 0 ? -1L : totalSeconds * 1000L;
            } else {
                millis = args[2].equalsIgnoreCase("never")
                        ? -1L : Text.parseDuration(args[2], Long.MIN_VALUE);
            }
            if (millis == Long.MIN_VALUE) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setResetMillis(millis);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.time-set", "table", table.getName(), "time", Text.formatTime(millis));
            return;
        }
        if (sub.equals("cost")) {
            double value = Text.parseDouble(args[2], -1);
            if (value < 0) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setCost(value);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.cost-set", "table", table.getName(), "amount", String.valueOf(value));
            return;
        }
        if (sub.equals("rolls")) {
            int[] range = ItemUtil.parseRange(args.length > 3 ? args[2] + "-" + args[3] : args[2], 1, 1);
            table.setMinRolls(range[0]);
            table.setMaxRolls(range[1]);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.rolls-set", "table", table.getName(),
                    "min", String.valueOf(range[0]), "max", String.valueOf(range[1]));
            return;
        }
        if (sub.equals("searchtime")) {
            double seconds = Text.parseDouble(args[2], -2);
            if (seconds < -1) {
                messages.send(sender, "general.invalid-number", "input", args[2]);
                return;
            }
            table.setSearchMillis(seconds < 0 ? -1L : (long) (seconds * 1000.0D));
            plugin.getLootManager().save(table);
            messages.send(sender, "command.searchtime-set", "table", table.getName(), "time", String.valueOf(seconds));
            return;
        }
        if (sub.equals("permission")) {
            String value = args[2].equalsIgnoreCase("none") ? "" : args[2];
            table.setPermission(value);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.permission-set", "table", table.getName(),
                    "value", value.isEmpty() ? "无" : value);
        }
    }

    private void handleList(CommandSender sender, String sub, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 4) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        String action = args[2].toLowerCase(Locale.ROOT);
        String value = Text.join(args, " ", 3).trim();
        List<String> target;
        if (sub.equals("condition")) {
            target = table.getConditions();
        } else if (sub.equals("command")) {
            target = table.getCommands();
        } else if (sub.equals("message")) {
            target = table.getMessages();
        } else {
            target = table.getCollections();
        }
        if (value.isEmpty()) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        if (action.equals("add")) {
            if (sub.equals("collection")) {
                if (value.equalsIgnoreCase(table.getName())) {
                    messages.send(sender, "command.collection-self");
                    return;
                }
                if (!plugin.getLootManager().exists(value)) {
                    messages.send(sender, "command.not-found", "table", value);
                    return;
                }
                if (!table.addCollection(value)) {
                    messages.send(sender, "general.unknown-command");
                    return;
                }
                messages.send(sender, "command.collection-added", "table", value);
            } else if (sub.equals("condition")) {
                if (!table.addCondition(value)) {
                    messages.send(sender, "general.unknown-command");
                    return;
                }
                messages.send(sender, "command.condition-added", "condition", value);
            } else if (sub.equals("message")) {
                if (!table.addMessage(value)) {
                    messages.send(sender, "command.message-full");
                    return;
                }
                messages.send(sender, "command.message-added", "message", value);
            } else {
                if (!table.addCommandValue(value)) {
                    messages.send(sender, "general.unknown-command");
                    return;
                }
                messages.send(sender, "command.cmd-added", "command", value);
            }
            plugin.getLootManager().save(table);
            return;
        }
        if (action.equals("remove")) {
            int index = Text.parseInt(value, -1) - 1;
            if (index < 0 || index >= target.size()) {
                messages.send(sender, "command.entry-index-invalid", "input", value);
                return;
            }
            String removed = target.remove(index);
            plugin.getLootManager().save(table);
            if (sub.equals("collection")) {
                messages.send(sender, "command.collection-removed",
                        "index", String.valueOf(index + 1), "table", removed);
            } else if (sub.equals("condition")) {
                messages.send(sender, "command.condition-removed",
                        "index", String.valueOf(index + 1), "condition", removed);
            } else if (sub.equals("message")) {
                messages.send(sender, "command.message-removed",
                        "index", String.valueOf(index + 1), "message", removed);
            } else {
                messages.send(sender, "command.cmd-removed",
                        "index", String.valueOf(index + 1), "command", removed);
            }
            return;
        }
        messages.send(sender, "general.unknown-command");
    }
}
