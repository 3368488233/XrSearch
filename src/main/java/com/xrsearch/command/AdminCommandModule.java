package com.xrsearch.command;

import com.xrsearch.XrSearch;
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
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.hook.ItemsAdderHook;
import com.xrsearch.util.BackupUtil;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.hook.PlaceholderHook;
import com.xrsearch.hook.WorldGuardHook;
import com.xrsearch.web.WebEditorServer;

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
class AdminCommandModule extends CommandModuleSupport {
    AdminCommandModule(XrSearch plugin, XrCommand owner) {
        super(plugin, owner);
    }

    public void version(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        messages.send(sender, "command.version",
                "version", plugin.getDescription().getVersion(),
                "server", Bukkit.getBukkitVersion(),
                "compat", Compat.compatName()
                        + " | CE " + (CraftEngineHook.isEnabled() ? "已挂钩" : "未启用")
                        + " | IA " + (ItemsAdderHook.isEnabled() ? "已挂钩" : "未启用"));
        return;
    }


    public void reload(CommandSender sender, String[] args, String sub) {
        long start = System.currentTimeMillis();
        try {
            boolean reloaded = plugin.reloadAllChecked();
            // reloadAll 会整体替换 Messages 快照，重新取一次才能显示新语言文件里的文本。
            if (reloaded) {
                plugin.getMessages().send(sender, "general.reload",
                        "time", String.valueOf(System.currentTimeMillis() - start));
            } else {
                plugin.getMessages().send(sender, "general.reload-busy");
            }
        } catch (Throwable exception) {
            plugin.getMessages().send(sender, "general.reload-failed", "error", exception.getMessage());
        }
        return;
    }


    public void status(CommandSender sender, String[] args, String sub) {
        sendStatus(sender);
        return;
    }


    public void migrate(CommandSender sender, String[] args, String sub) {
        if (plugin.isStorageDegraded()) {
            sender.sendMessage(Text.color("&c当前处于 YAML 降级状态，无法回迁。请先恢复数据库并重启，再执行 /xrs migrate。"));
            return;
        }
        int migrated = plugin.migrateYamlToDatabase();
        if (migrated < 0) {
            sender.sendMessage(Text.color("&c回迁失败：当前不是可用的 SQL 存储，或 data.yml 不存在/不可读。"));
        } else {
            sender.sendMessage(Text.color("&a已从 data.yml 合并 &e" + migrated + " &a条冷却记录到数据库。"));
        }
        return;
    }


    public void compat(CommandSender sender, String[] args, String sub) {
        if (args.length >= 2 && args[1].equalsIgnoreCase("backup-list")) {
            handleBackup(sender, new String[]{"backup", "list"});
            return;
        }
        if (args.length >= 3 && args[1].equalsIgnoreCase("rollback")) {
            handleBackup(sender, new String[]{"backup", "restore", args[2]});
            return;
        }
        handleCompat(sender);
        return;
    }


    public void backup(CommandSender sender, String[] args, String sub) {
        handleBackup(sender, args);
        return;
    }


    public void clean(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        long cleanBefore = System.currentTimeMillis() - 30L * 24L * 3600L * 1000L;
        // 一次性/超长冷却点位的旧记录不能被“清理过期数据”误删，先做保守保护。
        int cleaned = plugin.getStorage().clean(cleanBefore,
                plugin.getSearchManager().preserveKeysForClean(cleanBefore));
        int invalid = plugin.getSearchManager().cleanInvalid();
        messages.send(sender, "command.cleaned", "count", String.valueOf(cleaned));
        if (invalid > 0) {
            messages.send(sender, "command.cleaned-invalid", "count", String.valueOf(invalid));
        }
        return;
    }


    /** 备份、列出或恢复 config/loot/points；数据库需停服备份。 */
    private void handleBackup(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "create";
        if (action.equals("list")) {
            List<String> backups = BackupUtil.list(plugin);
            messages.sendRaw(sender, "command.backup-list-header", "count", String.valueOf(backups.size()));
            if (backups.isEmpty()) {
                messages.sendRaw(sender, "command.backup-empty");
                return;
            }
            for (String name : backups) {
                messages.sendRaw(sender, "command.backup-list-line", "name", name);
            }
            return;
        }
        if (action.equals("restore") || action.equals("rollback")) {
            if (args.length < 3) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            if (!BackupUtil.isSafeName(args[2])) {
                messages.send(sender, "command.backup-invalid", "name", args[2]);
                return;
            }
            final CommandSender backupSender = sender;
            final String backupName = args[2];
            Runnable restoreTask = new Runnable() {
                @Override
                public void run() {
                    if (!BackupUtil.restore(plugin, backupName)) {
                        sendToSender(backupSender, "command.backup-not-found", "name", backupName);
                        return;
                    }
                    boolean reloaded = plugin.reloadAllChecked();
                    if (reloaded) {
                        sendToSender(backupSender, "command.backup-restored", "name", backupName);
                    } else {
                        sendToSender(backupSender, "command.backup-restored-reload-failed", "name", backupName);
                    }
                }
            };
            if (Compat.isFolia()) {
                // 恢复会替换全局配置、网页监听器与区域任务，必须回全局线程执行；
                // 完成提示再投递回玩家区域线程。
                Scheduler.run(restoreTask);
            } else {
                restoreTask.run();
            }
            return;
        }
        if (!action.equals("create")) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        try {
            String name = BackupUtil.create(plugin);
            messages.send(sender, "command.backup-created", "name", name);
        } catch (Throwable exception) {
            messages.send(sender, "command.backup-failed", "error", exception.getMessage());
        }
    }

    /** 输出轻量兼容诊断，不读写数据库、不执行任何奖励。 */
    private void handleCompat(CommandSender sender) {
        Messages messages = plugin.getMessages();
        List<LootTable> tables = new ArrayList<LootTable>(plugin.getLootManager().getTables());
        int entries = 0;
        int emptyTables = 0;
        int missingCollections = 0;
        for (LootTable table : tables) {
            entries += table.getEntries().size();
            // “空表”必须按真正可发放的内容判断：只有消息奖励的表也是可用的，
            // 不能因为 entries/collections 为空就误报为空表。
            if (table.getEntries().isEmpty() && table.getCollections().isEmpty()
                    && table.getCommands().isEmpty() && table.getMessages().isEmpty()
                    && table.getMoney() <= 0.0D && table.getExp() <= 0) {
                emptyTables++;
            }
            for (String collection : table.getCollections()) {
                if (!plugin.getLootManager().exists(collection)) {
                    missingCollections++;
                }
            }
        }
        messages.sendRaw(sender, "command.compat-header");
        sendInfoLine(sender, "版本", plugin.getDescription().getVersion());
        sendInfoLine(sender, "服务端", Bukkit.getBukkitVersion());
        sendInfoLine(sender, "兼容模式", Compat.compatName());
        sendInfoLine(sender, "存储", plugin.getSettings().storageType);
        sendInfoLine(sender, "战利品表", String.valueOf(tables.size()));
        sendInfoLine(sender, "条目总数", String.valueOf(entries));
        sendInfoLine(sender, "空表", String.valueOf(emptyTables));
        sendInfoLine(sender, "失效子奖池", String.valueOf(missingCollections));
        sendInfoLine(sender, "绑定点位", String.valueOf(plugin.getSearchManager().getPoints().size()));
        sendInfoLine(sender, "虚拟点位键", String.valueOf(plugin.getSearchManager().virtualKeyCount()));
        sendInfoLine(sender, "网页编辑器",
                plugin.getWebEditor() == null || !plugin.getWebEditor().isRunning() ? "未启动" : "已启动");
        sendInfoLine(sender, "挂钩",
                "Vault=" + onOff(VaultHook.isEnabled())
                        + " PAPI=" + onOff(PlaceholderHook.isEnabled())
                        + " WG=" + onOff(WorldGuardHook.isEnabled())
                        + " CE=" + onOff(CraftEngineHook.isEnabled())
                        + " IA=" + onOff(ItemsAdderHook.isEnabled()));
    }

    /** /xrs status：把最容易误判的存储降级、会话数和网页监听状态直接打出来。 */
    private void sendStatus(CommandSender sender) {
        sender.sendMessage(Text.color("&8&m--------&r &bXrSearch 状态 &8&m--------"));
        sender.sendMessage(Text.color("&7版本: &f" + plugin.getDescription().getVersion()
                + " &8| &7服务端: &f" + Bukkit.getBukkitVersion()));
        sender.sendMessage(Text.color("&7存储: &f" + plugin.getStorageStatus()));
        if (plugin.isStorageDegraded()) {
            sender.sendMessage(Text.color("&c警告: 数据库与 YAML 可能分离；恢复数据库后执行 /xrs migrate 合并。"));
        }
        sender.sendMessage(Text.color("&7战利品表: &f" + plugin.getLootManager().getTables().size()
                + " &8| &7搜刮点: &f" + plugin.getSearchManager().size()
                + " &8| &7会话: &f" + plugin.getSearchManager().activeSessions()));
        WebEditorServer web = plugin.getWebEditor();
        sender.sendMessage(Text.color("&7网页编辑器: &f"
                + (web != null && web.isRunning() ? "运行中" : "未运行")
                + " &8| &7地址: &f" + (web != null && web.isRunning() ? web.url() : "无")));
    }
}
