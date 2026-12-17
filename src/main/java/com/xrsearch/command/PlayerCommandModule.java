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
import com.xrsearch.search.SearchPoint;
import org.bukkit.block.Block;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.block.Action;
import com.xrsearch.compat.Compat;
import org.bukkit.block.BlockFace;
import com.xrsearch.loot.LootGranter;
import com.xrsearch.hook.ItemsAdderHook;
import com.xrsearch.hook.CraftEngineHook;

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
class PlayerCommandModule extends CommandModuleSupport {
    PlayerCommandModule(XrSearchContext plugin, XrCommand owner) {
        super(plugin, owner);
    }

    public void test(CommandSender sender, String[] args, String sub) {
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
        final Player player = (Player) sender;
        final LootTable testTable = table;
        // Folia 的命令在全局线程执行，读取玩家位置和打开背包都必须回到玩家区域线程。
        runOnPlayerThread(player, new Runnable() {
            @Override
            public void run() {
                // 调试点用一次性虚拟点：不写冷却、不删脚下的方块，也不会在没有 points.yml 记录时污染真实点位。
                SearchPoint testPoint = SearchPoint.virtual(
                        "debug:" + player.getUniqueId() + ":" + java.util.UUID.randomUUID(),
                        player.getLocation(), testTable.getName(), true);
                plugin.getSearchManager().startSearch(player, testPoint, true);
            }
        });
        return;
    }


    public void touch(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (!(sender instanceof Player)) {
            messages.send(sender, "general.player-only");
            return;
        }
        final Player player = (Player) sender;
        final double radius;
        if (args.length >= 2) {
            Double parsedRadius = strictDouble(args[1], 1.0D, 256.0D);
            if (parsedRadius == null) {
                messages.send(sender, "general.invalid-number", "input", args[1]);
                return;
            }
            radius = parsedRadius.doubleValue();
        } else {
            radius = 6.0D;
        }
        // Folia 的命令在全局线程执行；点位坐标、玩家位置与方块读取都必须回到玩家区域线程。
        runOnPlayerThread(player, new Runnable() {
            @Override
            public void run() {
                if (!player.isOnline()) {
                    return;
                }
                SearchPoint nearest = null;
                double best = Double.MAX_VALUE;
                for (SearchPoint point : plugin.getSearchManager().getPoints()) {
                    org.bukkit.Location location = point.toLocation();
                    if (location == null || location.getWorld() == null
                            || !location.getWorld().equals(player.getWorld())) {
                        continue;
                    }
                    double distance = location.distance(player.getLocation());
                    if (distance <= radius && distance < best) {
                        best = distance;
                        nearest = point;
                    }
                }
                if (nearest == null) {
                    messages.send(player, "search.failed");
                    return;
                }
                Block block = nearest.toLocation().getBlock();
                PlayerInteractEvent event =
                        new PlayerInteractEvent(player,
                                Action.RIGHT_CLICK_BLOCK,
                                Compat.getItemInMainHand(player), block,
                                BlockFace.UP);
                org.bukkit.Bukkit.getPluginManager().callEvent(event);
            }
        });
        return;
    }


    public void spill(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (args.length < 5) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[1]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[1]);
            return;
        }
        final int coordLimit = 30000000;
        Integer parsedX = requireInt(sender, args[2], -coordLimit, coordLimit);
        if (parsedX == null) {
            return;
        }
        Integer parsedY = requireInt(sender, args[3], -64, 320);
        if (parsedY == null) {
            return;
        }
        Integer parsedZ = requireInt(sender, args[4], -coordLimit, coordLimit);
        if (parsedZ == null) {
            return;
        }
        int x = parsedX.intValue();
        int y = parsedY.intValue();
        int z = parsedZ.intValue();
        org.bukkit.World world = args.length >= 6 ? Bukkit.getWorld(args[5])
                : (sender instanceof Player ? ((Player) sender).getWorld()
                : (Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0)));
        if (world == null) {
            messages.send(sender, "general.player-not-found", "player", args.length >= 6 ? args[5] : "world");
            return;
        }
        final Player player = sender instanceof Player ? (Player) sender : null;
        final LootTable spillTable = table;
        final World spillWorld = world;
        final int spillX = x;
        final int spillY = y;
        final int spillZ = z;
        final org.bukkit.Location spillLocation = new org.bukkit.Location(
                spillWorld, spillX + 0.5D, spillY + 0.5D, spillZ + 0.5D);
        Runnable spillTask = new Runnable() {
            @Override
            public void run() {
                RollResult result = plugin.getLootManager().getRoller().roll(
                        spillTable, player, plugin.getLootManager());
                LootGranter.drop(plugin, player, result, spillLocation);
                sendToSender(sender, "command.spilled", "table", spillTable.getName(),
                        "world", spillWorld.getName(), "x", String.valueOf(spillX),
                        "y", String.valueOf(spillY), "z", String.valueOf(spillZ));
            }
        };
        // spill 的目标坐标可能和命令发送者不在同一个 Folia 区域，必须按坐标投递。
        if (!Scheduler.runAt(spillLocation, spillTask)) {
            messages.send(sender, "search.failed");
        }
        return;
    }


    public void link(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (!(sender instanceof Player)) {
            messages.send(sender, "general.player-only");
            return;
        }
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        final Player player = (Player) sender;
        final String tableSpec = args[1];
        for (String part : tableSpec.split(",")) {
            if (plugin.getLootManager().getTable(part.trim()) == null) {
                messages.send(sender, "command.not-found", "table", part.trim());
                return;
            }
        }
        if (SearchPoint.canonicalTable(tableSpec).isEmpty()) {
            messages.send(sender, "command.link-failed");
            return;
        }
        final String tier = args.length > 2 ? args[2] : "";
        runOnPlayerThread(player, new Runnable() {
            @Override
            public void run() {
                if (!player.isOnline()) {
                    return;
                }
                Block block = Compat.getTargetBlock(player, 6);
                if (block == null || block.getType() == Material.AIR) {
                    messages.send(player, "command.link-not-block");
                    return;
                }
                if (!plugin.getSettings().isAllowedBlock(block.getType())
                        && !ItemsAdderHook.isCustomBlock(block)
                        && !CraftEngineHook.isCustomBlock(block)) {
                    messages.send(player, "command.link-not-allowed", "block", block.getType().name());
                    return;
                }
                // 双箱子两半共享一个点位。先取出旧点位，避免出现“绑定成功”和
                // “已经绑定过了”两条互相矛盾的提示。
                SearchPoint existing = plugin.getSearchManager().getPoint(block);
                SearchPoint linked = plugin.getSearchManager().link(block, tableSpec, tier);
                if (linked == null) {
                    messages.send(player, "command.link-failed");
                    return;
                }
                if (existing != null) {
                    messages.send(player, "command.link-duplicate-container",
                            "world", existing.getWorld(),
                            "x", String.valueOf(existing.getX()),
                            "y", String.valueOf(existing.getY()),
                            "z", String.valueOf(existing.getZ()),
                            "table", tableSpec,
                            "tier", tier.isEmpty() ? "无" : tier);
                } else {
                    messages.send(player, "command.linked",
                            "world", block.getWorld().getName(),
                            "x", String.valueOf(block.getX()),
                            "y", String.valueOf(block.getY()),
                            "z", String.valueOf(block.getZ()),
                            "table", tableSpec,
                            "tier", tier.isEmpty() ? "无" : tier);
                }
            }
        });
        return;
    }


    public void unlink(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (!(sender instanceof Player)) {
            messages.send(sender, "general.player-only");
            return;
        }
        final Player player = (Player) sender;
        runOnPlayerThread(player, new Runnable() {
            @Override
            public void run() {
                if (!player.isOnline()) {
                    return;
                }
                Block block = Compat.getTargetBlock(player, 6);
                if (block == null || block.getType() == Material.AIR) {
                    messages.send(player, "command.link-not-block");
                    return;
                }
                SearchPoint existing = plugin.getSearchManager().getPoint(block);
                if (existing != null && plugin.getSearchManager().hasActiveSessionAt(existing.key())) {
                    messages.send(player, "command.unlink-busy");
                    return;
                }
                if (plugin.getSearchManager().unlink(block)) {
                    messages.send(player, "command.unlinked");
                } else {
                    messages.send(player, "command.no-point");
                }
            }
        });
        return;
    }


    public void auto(CommandSender sender, String[] args, String sub) {
        Messages messages = plugin.getMessages();
        if (!(sender instanceof Player)) {
            messages.send(sender, "general.player-only");
            return;
        }
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        final String tableSpec = args[1];
        for (String part : tableSpec.split(",")) {
            if (plugin.getLootManager().getTable(part.trim()) == null) {
                messages.send(sender, "command.not-found", "table", part.trim());
                return;
            }
        }
        if (SearchPoint.canonicalTable(tableSpec).isEmpty()) {
            messages.send(sender, "command.link-failed");
            return;
        }
        final int safeRadius;
        if (args.length > 2) {
            Integer parsedRadius = requireInt(sender, args[2], 1, 32);
            if (parsedRadius == null) {
                return;
            }
            safeRadius = parsedRadius.intValue();
        } else {
            safeRadius = 10;
        }
        final Player player = (Player) sender;
        messages.send(sender, "command.auto-start", "radius", String.valueOf(safeRadius));
        runOnPlayerThread(player, new Runnable() {
            @Override
            public void run() {
                if (!player.isOnline()) {
                    return;
                }
                final Block center = player.getLocation().getBlock();
                plugin.getSearchManager().autoLinkAsync(player, center, safeRadius, tableSpec,
                        new java.util.function.Consumer<Integer>() {
                            @Override
                            public void accept(Integer count) {
                                messages.send(player, "command.auto-done",
                                        "count", String.valueOf(count == null ? 0 : count.intValue()));
                            }
                        });
            }
        });
        return;
    }


    public void give(CommandSender sender, String[] args, String sub) {
        handleGive(sender, args);
        return;
    }


    public void anigive(CommandSender sender, String[] args, String sub) {
        handleAniGive(sender, args, sub.equals("anigive"));
        return;
    }


    public void reset(CommandSender sender, String[] args, String sub) {
        handleReset(sender, args);
        return;
    }


    public void points(CommandSender sender, String[] args, String sub) {
        handlePoints(sender, args);
        return;
    }


    /**
     * 语雀 Wiki 的 aniget / anigive：强制走搜刮动画 GUI，即使表开了自动拾取。
     * 使用一次性虚拟点，不写冷却、不绑定方块、不扣费；权限与表条件仍由 startSearch 校验。
     */
    private void handleAniGive(CommandSender sender, String[] args, boolean other) {
        Messages messages = plugin.getMessages();
        Player player;
        LootTable table;
        if (other) {
            if (args.length < 3) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            player = Bukkit.getPlayerExact(args[1]);
            if (player == null) {
                messages.send(sender, "general.player-not-found", "player", args[1]);
                return;
            }
            table = plugin.getLootManager().getTable(args[2]);
        } else {
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return;
            }
            player = (Player) sender;
            table = plugin.getLootManager().getTable(args[1]);
        }
        if (table == null) {
            messages.send(sender, "command.not-found", "table", other ? args[2] : args[1]);
            return;
        }
        final Player aniPlayer = player;
        final LootTable aniTable = table;
        final boolean aniOther = other;
        Runnable aniTask = new Runnable() {
            @Override
            public void run() {
                if (!aniPlayer.isOnline()) {
                    return;
                }
                String key = "ani:" + aniPlayer.getUniqueId() + ":" + java.util.UUID.randomUUID();
                boolean started = plugin.getSearchManager().startPreviewSearch(
                        aniPlayer, key, aniTable.getName(), aniPlayer.getLocation());
                if (!started) {
                    sendToSender(sender, "command.aniget-failed", "table", aniTable.getName());
                    return;
                }
                if (aniOther) {
                    plugin.getMessages().send(aniPlayer, "command.anigive-received",
                            "table", aniTable.getName());
                    sendToSender(sender, "command.anigive-opened",
                            "player", aniPlayer.getName(), "table", aniTable.getName());
                } else {
                    sendToSender(sender, "command.aniget-opened", "table", aniTable.getName());
                }
            }
        };
        if (Compat.isFolia()) {
            Scheduler.runFor(aniPlayer, aniTask);
        } else {
            aniTask.run();
        }
    }

    private void handleGive(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 3) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            messages.send(sender, "general.player-not-found", "player", args[1]);
            return;
        }
        LootTable table = plugin.getLootManager().getTable(args[2]);
        if (table == null) {
            messages.send(sender, "command.not-found", "table", args[2]);
            return;
        }
        // 单次命令最多发 100 次，避免管理员误输大数字导致主线程长时间抽奖/掉物。
        final int times;
        if (args.length > 3) {
            Integer parsedTimes = requireInt(sender, args[3], 1, 100);
            if (parsedTimes == null) {
                return;
            }
            times = parsedTimes.intValue();
        } else {
            times = 1;
        }
        final Player giveTarget = target;
        final LootTable giveTable = table;
        Runnable giveTask = new Runnable() {
            @Override
            public void run() {
                if (!giveTarget.isOnline()) {
                    return;
                }
                for (int i = 0; i < times; i++) {
                    RollResult result = plugin.getLootManager().getRoller().roll(
                            giveTable, giveTarget, plugin.getLootManager());
                    // 统一走发放器：物品/钱/经验/命令都有 null 与异常保护，避免调试命令在主线程中断。
                    LootGranter.give(plugin, giveTarget, result);
                }
                plugin.getMessages().send(giveTarget, "search.finish", "amount", String.valueOf(times));
                sendToSender(sender, "command.given",
                        "player", giveTarget.getName(),
                        "amount", String.valueOf(times),
                        "table", giveTable.getName());
            }
        };
        if (Compat.isFolia()) {
            Scheduler.runFor(giveTarget, giveTask);
        } else {
            giveTask.run();
        }
    }

    private void handleReset(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        if (args.length < 2) {
            messages.send(sender, "general.unknown-command");
            return;
        }
        String tableName = args[1];
        if (!tableName.equalsIgnoreCase("all") && plugin.getLootManager().getTable(tableName) == null) {
            messages.send(sender, "command.not-found", "table", tableName);
            return;
        }
        if (args.length > 2) {
            Player target = Bukkit.getPlayerExact(args[2]);
            if (target == null) {
                messages.send(sender, "general.player-not-found", "player", args[2]);
                return;
            }
            final Player resetTarget = target;
            plugin.getSearchManager().resetPlayerAsync(resetTarget, tableName,
                    new java.util.function.Consumer<com.xrsearch.storage.Storage.DeleteResult>() {
                        @Override
                        public void accept(com.xrsearch.storage.Storage.DeleteResult result) {
                            if (result == null || !result.success) {
                                messages.send(sender, "general.reload-failed",
                                        "error", "冷却删除失败，请稍后重试");
                                return;
                            }
                            messages.send(sender, "command.reset-done",
                                    "target", resetTarget.getName(), "table", tableName);
                            messages.send(sender, "command.cleaned",
                                    "count", String.valueOf(result.affected));
                        }
                    });
            return;
        }
        plugin.getSearchManager().resetTableAsync(tableName,
                new java.util.function.Consumer<com.xrsearch.storage.Storage.DeleteResult>() {
                    @Override
                    public void accept(final com.xrsearch.storage.Storage.DeleteResult result) {
                        if (result == null || !result.success) {
                            messages.send(sender, "general.reload-failed",
                                    "error", "冷却删除失败，请稍后重试");
                            return;
                        }
                        if (!tableName.equalsIgnoreCase("all")) {
                            messages.send(sender, "command.reset-done",
                                    "target", "全体玩家", "table", tableName);
                            messages.send(sender, "command.cleaned",
                                    "count", String.valueOf(result.affected));
                            return;
                        }
                        // resetTable 只删除当前已知点位；all 还需在异步线程清空数据库孤儿记录，
                        // 只有 clearAll 确认全量成功后才提示成功（P0-01/P1-05）。
                        Scheduler.runAsync(new Runnable() {
                            @Override
                            public void run() {
                                final com.xrsearch.storage.Storage.DeleteResult cleared =
                                        plugin.getStorage().clearAllChecked();
                                Runnable finish = new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!cleared.success) {
                                            messages.send(sender, "general.reload-failed",
                                                    "error", "冷却清空失败，请稍后重试");
                                            return;
                                        }
                                        messages.send(sender, "command.reset-done",
                                                "target", "全体玩家", "table", tableName);
                                        messages.send(sender, "command.cleaned",
                                                "count", String.valueOf(result.affected + cleared.affected));
                                    }
                                };
                                try {
                                    Scheduler.run(finish);
                                } catch (Throwable refused) {
                                    plugin.getLogger().warning("重置结果回调调度失败: " + refused.getMessage());
                                }
                            }
                        });
                    }
                });
    }

    private void handlePoints(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        String filter = args.length > 1 ? args[1].trim() : null;
        // 管理员常顺手打 /xrs points list；把 list/all/* 当成“不过滤”，
        // 否则它会被当成表名去匹配，明明有点位却显示 0 个。
        if (filter != null && ("list".equalsIgnoreCase(filter)
                || "all".equalsIgnoreCase(filter) || "*".equals(filter))) {
            filter = null;
        }
        if (filter != null && filter.isEmpty()) {
            filter = null;
        }
        List<SearchPoint> matched = new ArrayList<SearchPoint>();
        for (SearchPoint point : plugin.getSearchManager().getPoints()) {
            if (filter != null && !plugin.getSearchManager().containsTable(point, filter)) {
                continue;
            }
            matched.add(point);
        }
        // ConcurrentHashMap 的遍历顺序不稳定；按坐标文本排序，输出可复现、方便对照排查。
        Collections.sort(matched, XrCommand.POINT_ORDER);
        // 标题必须先输出；列表很长时，标题在末尾会让管理员以为命令没有响应。
        messages.send(sender, "command.points-header", "count", String.valueOf(matched.size()));
        for (SearchPoint point : matched) {
            messages.sendRaw(sender, "command.info-line",
                    "key", point.shortText(),
                    "value", point.getTable() + (point.getTier().isEmpty() ? "" : " &8[" + point.getTier() + "]"));
        }
    }
}
