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

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
abstract class CommandModuleSupport {
    protected final XrSearch plugin;
    protected final XrCommand owner;

    CommandModuleSupport(XrSearch plugin, XrCommand owner) {
        this.plugin = plugin;
        this.owner = owner;
    }

    protected String onOff(boolean value) {
        return value ? "开" : "关";
    }

    protected boolean isBoolean(String text) {
        return text != null && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")
                || text.equalsIgnoreCase("on") || text.equalsIgnoreCase("off")
                || text.equalsIgnoreCase("yes") || text.equalsIgnoreCase("no"));
    }

    protected boolean parseBoolean(String text, boolean fallback) {
        if (text == null) {
            return fallback;
        }
        if (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("on") || text.equalsIgnoreCase("yes")) {
            return true;
        }
        if (text.equalsIgnoreCase("false") || text.equalsIgnoreCase("off") || text.equalsIgnoreCase("no")) {
            return false;
        }
        return fallback;
    }

    protected double parseDouble(String text, double defaultValue) {
        try {
            return Double.parseDouble(text);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    /** Folia 下把命令反馈投递回发送者所在区域线程；控制台发送不需要切换。 */
    protected void sendToSender(final CommandSender sender, final String path, final String... replacements) {
        if (Compat.isFolia() && sender instanceof Player) {
            final String[] copy = replacements == null ? null : replacements.clone();
            Scheduler.runFor((Player) sender, new Runnable() {
                @Override
                public void run() {
                    plugin.getMessages().send(sender, path, copy);
                }
            });
            return;
        }
        plugin.getMessages().send(sender, path, replacements);
    }

    /** 命令线程兼容：Folia 下把界面/实体操作切回玩家区域线程。 */
    protected void runOnPlayerThread(Player player, Runnable task) {
        if (player == null || task == null) {
            return;
        }
        if (Compat.isFolia()) {
            Scheduler.runFor(player, task);
        } else {
            task.run();
        }
    }

    protected void sendInfoLine(CommandSender sender, String key, String value) {
        plugin.getMessages().sendRaw(sender, "command.info-line", "key", key, "value", value);
    }

}
