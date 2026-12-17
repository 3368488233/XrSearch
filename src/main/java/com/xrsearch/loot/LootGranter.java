package com.xrsearch.loot;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;

/**
 * 直接发放战利品（不经过搜刮界面）。
 * 用于 /xrs spill、命令发奖与测试等场景。
 */
public final class LootGranter {

    private LootGranter() {
    }

    /** 把战利品直接给玩家：物品进背包，钱/经验/命令同步结算 */
    public static void give(XrSearchContext plugin, Player player, RollResult result) {
        if (player == null || result == null) {
            return;
        }
        result.normalize();
        int given = 0;
        for (ItemStack item : result.getItems()) {
            if (++given > RollResult.MAX_ITEMS) {
                break;
            }
            if (item == null) {
                continue;
            }
            try {
                java.util.HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(item);
                if (leftover != null) {
                    for (ItemStack rest : leftover.values()) {
                        player.getWorld().dropItemNaturally(player.getLocation(), rest);
                    }
                }
            } catch (Throwable exception) {
                if (plugin != null) {
                    plugin.getLogger().warning("发放战利品物品失败: " + exception.getMessage());
                }
                // 背包 API 异常时至少把物品掉在玩家脚下，不能凭空消失。
                try {
                    player.getWorld().dropItemNaturally(player.getLocation(), item);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootGranter.java:53", t);
                    // 玩家所在世界不可用时只能放弃
                }
            }
        }
        if (result.getMoney() > 0 && VaultHook.isEnabled()) {
            depositMoney(plugin, player, result.getMoney());
        }
        if (result.getExp() > 0) {
            try {
                player.giveExp(result.getExp());
            } catch (Throwable exception) {
                if (plugin != null) {
                    plugin.getLogger().warning("发放战利品经验失败: " + exception.getMessage());
                }
            }
        }
        runCommands(plugin, player, result.getCommands());
        sendMessages(player, result.getMessages());
    }

    /** 把战利品掉落在世界坐标（物品掉地，钱/经验/命令给 player，可为 null） */
    public static void drop(XrSearchContext plugin, Player player, RollResult result, Location location) {
        if (result == null || location == null || location.getWorld() == null) {
            return;
        }
        result.normalize();
        final List<ItemStack> items = new java.util.ArrayList<ItemStack>();
        for (ItemStack item : result.getItems()) {
            if (items.size() >= RollResult.MAX_ITEMS) {
                break;
            }
            if (item != null) {
                items.add(item);
            }
        }
        if (Compat.isFolia()) {
            // 掉落坐标可能不在命令发送者所在区域；必须投递到目标方块所属区域线程。
            final XrSearchContext owner = plugin;
            final Location target = location;
            if (!Scheduler.runLaterAt(target, 0L, new Runnable() {
                @Override
                public void run() {
                    dropItems(owner, target, items);
                }
            }) && plugin != null) {
                plugin.getLogger().warning("无法投递战利品掉落任务，目标区域已卸载: "
                        + location.getWorld().getName() + " " + location.getBlockX()
                        + "," + location.getBlockY() + "," + location.getBlockZ());
            }
        } else {
            dropItems(plugin, location, items);
        }
        if (player != null) {
            // 物品掉落在 location 所在区域；钱/经验/消息属于玩家状态。
            // Folia 下 spill 的坐标可能和玩家不在同一区域，必须切回玩家区域线程。
            final XrSearchContext owner = plugin;
            final Player target = player;
            final RollResult reward = result;
            if (Compat.isFolia()) {
                Scheduler.runFor(target, new Runnable() {
                    @Override
                    public void run() {
                        if (target.isOnline()) {
                            awardPlayerExtras(owner, target, reward);
                        }
                    }
                });
            } else {
                awardPlayerExtras(owner, target, result);
            }
        }
    }

    /** 在当前区域线程把物品掉到地上；单个物品失败不影响其余物品。 */
    private static void dropItems(XrSearchContext plugin, Location location, List<ItemStack> items) {
        if (location == null || location.getWorld() == null || items == null) {
            return;
        }
        World world = location.getWorld();
        for (ItemStack item : items) {
            if (item == null) {
                continue;
            }
            try {
                world.dropItemNaturally(location, item);
            } catch (Throwable exception) {
                if (plugin != null) {
                    plugin.getLogger().warning("掉落战利品物品失败: " + exception.getMessage());
                }
            }
        }
    }

    /** 发放只属于玩家状态的部分：金币、经验、命令、消息。 */
    private static void awardPlayerExtras(XrSearchContext plugin, Player player, RollResult result) {
        if (player == null || result == null) {
            return;
        }
        if (result.getMoney() > 0 && VaultHook.isEnabled()) {
            depositMoney(plugin, player, result.getMoney());
        }
        if (result.getExp() > 0) {
            try {
                player.giveExp(result.getExp());
            } catch (Throwable exception) {
                if (plugin != null) {
                    plugin.getLogger().warning("发放战利品经验失败: " + exception.getMessage());
                }
            }
        }
        runCommands(plugin, player, result.getCommands());
        sendMessages(player, result.getMessages());
    }

    /** 统一处理经济发奖：Vault 返回 false 与抛异常都不能静默吞掉。 */
    private static void depositMoney(XrSearchContext plugin, Player player, double amount) {
        try {
            if (!VaultHook.deposit(player, amount) && plugin != null) {
                plugin.getLogger().warning("发放战利品金币失败（经济插件返回 false），玩家: "
                        + player.getName() + "，金额: " + amount);
            }
        } catch (Throwable exception) {
            if (plugin != null) {
                plugin.getLogger().warning("发放战利品金币异常，玩家: " + player.getName()
                        + "，金额: " + amount + "，原因: " + exception.getMessage());
            }
        }
    }

    /** 把战利品表配置的消息发给玩家，支持颜色与 %player% 占位符 */
    public static void sendMessages(final Player player, final List<String> messages) {
        if (player == null || messages == null || messages.isEmpty()) {
            return;
        }
        if (Compat.isFolia()) {
            // 区域线程回调时玩家可能已切到另一个区域，消息必须切回玩家所在区域。
            final java.util.List<String> snapshot = new java.util.ArrayList<String>();
            for (String message : messages) {
                if (snapshot.size() >= RollResult.MAX_MESSAGES) {
                    break;
                }
                snapshot.add(message);
            }
            Scheduler.runFor(player, new Runnable() {
                @Override
                public void run() {
                    sendMessagesNow(player, snapshot);
                }
            });
            return;
        }
        sendMessagesNow(player, messages);
    }

    private static void sendMessagesNow(Player player, List<String> messages) {
        int sent = 0;
        for (String message : messages) {
            if (++sent > RollResult.MAX_MESSAGES) {
                break;
            }
            if (message == null || message.trim().isEmpty()) {
                continue;
            }
            String parsed = message.replace("%player%", player.getName())
                    .replace("%uuid%", player.getUniqueId().toString());
            try {
                player.sendMessage(Text.color(parsed));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootGranter.java:221", t);
                // 单条消息异常不能影响物品/金钱发放
            }
        }
    }

    /** 执行战利品命令奖励，供搜刮、spill 与命令发奖复用 */
    public static void runCommands(final XrSearchContext plugin, final Player player, final List<String> commands) {
        if (commands == null || commands.isEmpty()) {
            return;
        }
        if (Compat.isFolia()) {
            // Folia 的控制台命令必须在全局线程派发；区域线程直接 dispatch 会抛线程检查。
            final List<String> snapshot = new java.util.ArrayList<String>();
            for (String command : commands) {
                if (snapshot.size() >= RollResult.MAX_COMMANDS) {
                    break;
                }
                snapshot.add(command);
            }
            Runnable commandTask = new Runnable() {
                @Override
                public void run() {
                    runCommandsNow(plugin, player, snapshot);
                }
            };
            // Folia 的命令派发入口在全局区域线程；不能在玩家区域线程直接
            // Bukkit.dispatchCommand（会触发线程检查）。命令内部若要改玩家状态，
            // 由对应命令插件自行切回玩家区域。
            Scheduler.run(commandTask);
            return;
        }
        runCommandsNow(plugin, player, commands);
    }

    private static void runCommandsNow(XrSearchContext plugin, Player player, List<String> commands) {
        int executed = 0;
        for (String command : commands) {
            if (++executed > RollResult.MAX_COMMANDS) {
                break;
            }
            if (command == null || command.trim().isEmpty()) {
                continue;
            }
            String clean = command.trim();
            if (clean.length() > 8192) {
                clean = clean.substring(0, 8192);
            }
            if (clean.indexOf('\n') >= 0 || clean.indexOf('\r') >= 0) {
                // 命令奖励绝不能跨行执行，避免网页编辑器/复制粘贴注入第二条命令。
                if (plugin != null) {
                    plugin.getLogger().warning("命令奖励包含换行，已拒绝执行: " + clean.replace('\n', ' ').replace('\r', ' '));
                }
                continue;
            }
            String parsed = clean.replace("%player%", player == null ? "" : player.getName())
                    .replace("%uuid%", player == null ? "" : player.getUniqueId().toString());
            try {
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(),
                        parsed.startsWith("/") ? parsed.substring(1) : parsed);
            } catch (Throwable exception) {
                if (plugin != null) {
                    plugin.getLogger().warning("执行命令奖励失败: " + parsed + " - " + exception.getMessage());
                }
            }
        }
    }
}
