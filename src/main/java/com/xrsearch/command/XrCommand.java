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
public class XrCommand implements CommandExecutor, TabCompleter {

    private final XrSearch plugin;
    /** 表名排序器：无状态、可复用，避免每条 /xrs list 都新建一个匿名比较器。 */
    private static final Comparator<LootTable> TABLE_NAME_ORDER = new Comparator<LootTable>() {
        @Override
        public int compare(LootTable left, LootTable right) {
            return left.getName().compareToIgnoreCase(right.getName());
        }
    };
    /** 点位排序器：按坐标文本排序，保证 /xrs points list 输出稳定可复现。 */
    private static final Comparator<SearchPoint> POINT_ORDER = new Comparator<SearchPoint>() {
        @Override
        public int compare(SearchPoint left, SearchPoint right) {
            return left.shortText().compareTo(right.shortText());
        }
    };
    /** Folia 命令线程闸门：避免 onCommand 被自身重复调度。 */
    private static final ThreadLocal<Boolean> REGION_DISPATCH = new ThreadLocal<Boolean>();

    /** 子命令帮助：用法 / 说明 / 权限 */
    private static final String[][] HELP = {
            {"help [页码]", "显示帮助", ""},
            {"list", "列出所有战利品表", "xrsearch.command.list"},
            {"info <表>", "查看战利品表详情", "xrsearch.command.info"},
            {"create|make <表>", "创建一张战利品表", "xrsearch.command.create"},
            {"delete <表>", "删除战利品表", "xrsearch.command.delete"},
            {"rename <旧名> <新名>", "重命名战利品表", "xrsearch.command.manage"},
            {"copy <源表> <目标表>", "复制战利品表", "xrsearch.command.manage"},
            {"editor", "打开网页编辑器地址", "xrsearch.command.edit"},
            {"edit <表>", "打开游戏内可视化编辑器", "xrsearch.command.edit"},
            {"link <表> [分级]", "把看向的方块绑定为搜刮点", "xrsearch.command.link"},
            {"unlink", "解除看向方块的绑定", "xrsearch.command.unlink"},
            {"auto <表> [半径]", "自动扫描附近容器并绑定", "xrsearch.command.link"},
            {"add <表> hand [权重]", "把手持物品加入战利品表", "xrsearch.command.manage"},
            {"add <表> item <材质> [数量] [权重]", "直接添加指定物品", "xrsearch.command.manage"},
            {"add <表> ce <ID> [数量] [权重]", "添加 CraftEngine 自定义物品", "xrsearch.command.manage"},
            {"add <表> money|exp <数值>", "设置金钱或经验奖励", "xrsearch.command.manage"},
            {"add <表> command <命令>", "添加命令奖励", "xrsearch.command.manage"},
            {"add <表> message <消息>", "添加发奖消息", "xrsearch.command.manage"},
            {"remove <表> <序号>", "删除某一条战利品", "xrsearch.command.manage"},
            {"money <表> <金额>", "设置金钱奖励", "xrsearch.command.manage"},
            {"exp <表> <经验>", "设置经验奖励", "xrsearch.command.manage"},
            {"time <表> <时间>", "设置冷却（300/5m/1h/-1/never）", "xrsearch.command.manage"},
            {"time <表> <天> <时> <分> <秒>", "按天/时/分/秒设置冷却", "xrsearch.command.manage"},
            {"global <表> [true|false]", "切换或设置全局/个人模式", "xrsearch.command.manage"},
            {"autoloot <表> [true|false]", "切换或设置自动拾取", "xrsearch.command.manage"},
            {"break <表> [true|false]", "切换或设置搜完消失", "xrsearch.command.manage"},
            {"round <表> [true|false]", "切换或设置冷却整点取整", "xrsearch.command.manage"},
            {"cost <表> <金额>", "设置开启花费", "xrsearch.command.manage"},
            {"rolls <表> <最小> [最大]", "设置掉落数量", "xrsearch.command.manage"},
            {"searchtime <表> <秒>", "设置搜刮耗时", "xrsearch.command.manage"},
            {"permission <表> <节点|none>", "设置权限要求", "xrsearch.command.manage"},
            {"tier <表> <序号> <auto|品质>", "设置单条战利品的品质算法", "xrsearch.command.manage"},
            {"condition <表> add|remove <内容>", "管理开启条件", "xrsearch.command.manage"},
            {"command <表> add|remove <内容>", "管理命令奖励", "xrsearch.command.manage"},
            {"message <表> add|remove <内容>", "管理发奖消息", "xrsearch.command.manage"},
            {"collection <表> add|remove <子表>", "管理子奖池", "xrsearch.command.manage"},
            {"give <玩家> <表> [次数]", "强制给予玩家战利品", "xrsearch.command.give"},
            {"aniget <表>", "自己打开带搜刮动画的奖励界面", "xrsearch.command.give"},
            {"anigive <玩家> <表>", "让指定在线玩家打开动画奖励界面", "xrsearch.command.give"},
            {"spill <表> <x> <y> <z> [世界]", "在指定位置洒出战利品", "xrsearch.command.spill"},
            {"reset <表|all> [玩家]", "重置搜刮冷却", "xrsearch.command.reset"},
            {"points [表]", "查看已绑定的搜刮点", "xrsearch.command.list"},
            {"compat [report]", "输出兼容与配置诊断报告", "xrsearch.command.info"},
            {"backup [list|restore <备份名>]", "备份或恢复配置/掉落表", "xrsearch.command.backup"},
            {"status", "查看存储/会话/网页状态", "xrsearch.command.info"},
            {"migrate", "把 data.yml 合并到当前数据库", "xrsearch.command.migrate"},
            {"clean", "清理过期数据", "xrsearch.command.clean"},
            {"test <表>", "调试：模拟一次搜刮（不记冷却）", "xrsearch.command.debug"},
            {"touch", "调试：模拟右键最近搜刮点", "xrsearch.command.debug"},
            {"reload", "重载配置与战利品表", "xrsearch.command.reload"},
            {"version", "查看版本与兼容信息", ""}
    };

    public XrCommand(XrSearch plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(final CommandSender sender, final Command command, final String label,
                             final String[] args) {
        // Folia 的命令入口在全局线程。玩家相关命令（读取主手、看向方块、开背包、
        // 传送/掉落）必须在玩家区域线程执行；控制台命令保持全局线程。
        if (Compat.isFolia() && sender instanceof Player
                && !Boolean.TRUE.equals(REGION_DISPATCH.get())) {
            final Player player = (Player) sender;
            final String[] copied = args == null ? new String[0] : args.clone();
            Runnable task = new Runnable() {
                @Override
                public void run() {
                    REGION_DISPATCH.set(Boolean.TRUE);
                    try {
                        onCommand(sender, command, label, copied);
                    } finally {
                        REGION_DISPATCH.remove();
                    }
                }
            };
            // reload 会替换全局配置/网页监听器，必须留在全局线程；其余玩家命令切区域线程。
            if (args != null && args.length > 0 && "reload".equalsIgnoreCase(args[0])) {
                Scheduler.run(task);
            } else {
                Scheduler.runFor(player, task);
            }
            return true;
        }
        if (args == null || args.length == 0) {
            sendHelp(sender, 1);
            return true;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        Messages messages = plugin.getMessages();

        if (sub.equals("help")) {
            sendHelp(sender, args.length >= 2 ? Text.parseInt(args[1], 1) : 1);
            return true;
        }
        // 语雀/PhatLoots Wiki 使用 /loot make；保留 create 旧写法。
        if (sub.equals("make")) {
            sub = "create";
        }
        if (sub.equals("version")) {
            messages.send(sender, "command.version",
                    "version", plugin.getDescription().getVersion(),
                    "server", Bukkit.getBukkitVersion(),
                    "compat", Compat.compatName()
                            + " | CE " + (com.xrsearch.hook.CraftEngineHook.isEnabled() ? "已挂钩" : "未启用")
                            + " | IA " + (com.xrsearch.hook.ItemsAdderHook.isEnabled() ? "已挂钩" : "未启用"));
            return true;
        }
        if (sub.equals("reload")) {
            if (!require(sender, "xrsearch.command.reload")) {
                return true;
            }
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
            return true;
        }
        if (sub.equals("status")) {
            if (!require(sender, "xrsearch.command.info")) {
                return true;
            }
            sendStatus(sender);
            return true;
        }
        if (sub.equals("migrate")) {
            if (!require(sender, "xrsearch.command.migrate")) {
                return true;
            }
            if (plugin.isStorageDegraded()) {
                sender.sendMessage(Text.color("&c当前处于 YAML 降级状态，无法回迁。请先恢复数据库并重启，再执行 /xrs migrate。"));
                return true;
            }
            int migrated = plugin.migrateYamlToDatabase();
            if (migrated < 0) {
                sender.sendMessage(Text.color("&c回迁失败：当前不是可用的 SQL 存储，或 data.yml 不存在/不可读。"));
            } else {
                sender.sendMessage(Text.color("&a已从 data.yml 合并 &e" + migrated + " &a条冷却记录到数据库。"));
            }
            return true;
        }
        if (sub.equals("list")) {
            if (!require(sender, "xrsearch.command.list")) {
                return true;
            }
            listTables(sender);
            return true;
        }
        if (sub.equals("create")) {
            if (!require(sender, "xrsearch.command.create")) {
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            String name = args[1];
            if (plugin.getLootManager().exists(name)) {
                messages.send(sender, "command.exists", "table", name);
                return true;
            }
            LootTable table = plugin.getLootManager().create(name);
            if (table == null) {
                messages.send(sender, "command.exists", "table", name);
                return true;
            }
            messages.send(sender, "command.created", "table", table.getName());
            return true;
        }
        if (sub.equals("rename") || sub.equals("copy")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            if (args.length < 3) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable source = plugin.getLootManager().getTable(args[1]);
            if (source == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            String target = LootTable.safeName(args[2]);
            if (plugin.getLootManager().exists(target)) {
                messages.send(sender, "command.exists", "table", target);
                return true;
            }
            if (sub.equals("copy")) {
                if (!plugin.getLootManager().copy(source.getName(), target)) {
                    messages.send(sender, "command.copy-failed", "table", target);
                    return true;
                }
                messages.send(sender, "command.copied", "source", source.getName(), "table", target);
                return true;
            }
            String oldName = source.getName();
            if (!plugin.getLootManager().rename(oldName, target)) {
                messages.send(sender, "command.rename-failed", "table", oldName);
                return true;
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
            return true;
        }
        if (sub.equals("delete")) {
            if (!require(sender, "xrsearch.command.delete")) {
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            // 删表会移除点位绑定并让进行中的会话失去冷却写入目标；
            // 这里不仅检查 active，还持有开始新会话的写锁，堵住“检查后刚开箱”的并发窗口。
            if (!plugin.getSearchManager().beginTableDelete(table.getName())) {
                messages.send(sender, "command.delete-busy");
                return true;
            }
            try {
                // 闸门内再取一次，覆盖等待写锁期间另一条命令已经完成删除的情况。
                LootTable current = plugin.getLootManager().getTable(args[1]);
                if (current == null) {
                    messages.send(sender, "command.not-found", "table", args[1]);
                    return true;
                }
                // 先解绑引用再删文件：若删除文件失败，留下的是可重新绑定的表，
                // 而不是一堆仍指向已消失表的点位。
                int unlinked = plugin.getSearchManager().unlinkTable(current.getName());
                if (!plugin.getLootManager().delete(current.getName())) {
                    messages.send(sender, "command.delete-failed", "table", current.getName());
                    return true;
                }
                messages.send(sender, "command.deleted", "table", current.getName());
                if (unlinked > 0) {
                    messages.send(sender, "command.unlinked", new String[0]);
                }
                return true;
            } finally {
                plugin.getSearchManager().endTableDelete();
            }
        }
        if (sub.equals("info")) {
            if (!require(sender, "xrsearch.command.info")) {
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            showInfo(sender, args[1]);
            return true;
        }
        if (sub.equals("edit")) {
            if (!require(sender, "xrsearch.command.edit")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            final Player editorPlayer = (Player) sender;
            final LootTable editorTable = table;
            runOnPlayerThread(editorPlayer, new Runnable() {
                @Override
                public void run() {
                    com.xrsearch.gui.EditorGUI.openMain(editorPlayer, editorTable, 0);
                }
            });
            return true;
        }
        if (sub.equals("editor")) {
            if (!require(sender, "xrsearch.command.edit")) {
                return true;
            }
            com.xrsearch.web.WebEditorServer editor = plugin.getWebEditor();
            String url = editor == null ? null : editor.url();
            if (url == null) {
                messages.send(sender, "command.editor-disabled");
                return true;
            }
            messages.send(sender, "command.editor-url", "url", url);
            return true;
        }
        if (sub.equals("test") || sub.equals("simulate")) {
            if (!require(sender, "xrsearch.command.debug")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            final Player player = (Player) sender;
            final LootTable testTable = table;
            // Folia 的命令在全局线程执行，读取玩家位置和打开背包都必须回到玩家区域线程。
            runOnPlayerThread(player, new Runnable() {
                @Override
                public void run() {
                    // 调试点用一次性虚拟点：不写冷却、不删脚下的方块，也不会在没有 points.yml 记录时污染真实点位。
                    com.xrsearch.search.SearchPoint testPoint = com.xrsearch.search.SearchPoint.virtual(
                            "debug:" + player.getUniqueId() + ":" + java.util.UUID.randomUUID(),
                            player.getLocation(), testTable.getName(), true);
                    plugin.getSearchManager().startSearch(player, testPoint, true);
                }
            });
            return true;
        }
        if (sub.equals("touch")) {
            if (!require(sender, "xrsearch.command.debug")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
            }
            final Player player = (Player) sender;
            final double radius = args.length >= 2 ? Math.max(1.0D, parseDouble(args[1], 6.0D)) : 6.0D;
            // Folia 的命令在全局线程执行；点位坐标、玩家位置与方块读取都必须回到玩家区域线程。
            runOnPlayerThread(player, new Runnable() {
                @Override
                public void run() {
                    if (!player.isOnline()) {
                        return;
                    }
                    com.xrsearch.search.SearchPoint nearest = null;
                    double best = Double.MAX_VALUE;
                    for (com.xrsearch.search.SearchPoint point : plugin.getSearchManager().getPoints()) {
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
                    org.bukkit.block.Block block = nearest.toLocation().getBlock();
                    org.bukkit.event.player.PlayerInteractEvent event =
                            new org.bukkit.event.player.PlayerInteractEvent(player,
                                    org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK,
                                    com.xrsearch.compat.Compat.getItemInMainHand(player), block,
                                    org.bukkit.block.BlockFace.UP);
                    org.bukkit.Bukkit.getPluginManager().callEvent(event);
                }
            });
            return true;
        }
        if (sub.equals("spill")) {
            if (!require(sender, "xrsearch.command.spill")) {
                return true;
            }
            if (args.length < 5) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            int x = Text.parseInt(args[2], 0);
            int y = Text.parseInt(args[3], 64);
            int z = Text.parseInt(args[4], 0);
            org.bukkit.World world = args.length >= 6 ? Bukkit.getWorld(args[5])
                    : (sender instanceof Player ? ((Player) sender).getWorld()
                    : (Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0)));
            if (world == null) {
                messages.send(sender, "general.player-not-found", "player", args.length >= 6 ? args[5] : "world");
                return true;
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
                    com.xrsearch.loot.LootGranter.drop(plugin, player, result, spillLocation);
                    sendToSender(sender, "command.spilled", "table", spillTable.getName(),
                            "world", spillWorld.getName(), "x", String.valueOf(spillX),
                            "y", String.valueOf(spillY), "z", String.valueOf(spillZ));
                }
            };
            // spill 的目标坐标可能和命令发送者不在同一个 Folia 区域，必须按坐标投递。
            if (!Scheduler.runAt(spillLocation, spillTask)) {
                messages.send(sender, "search.failed");
            }
            return true;
        }
        if (sub.equals("link")) {
            if (!require(sender, "xrsearch.command.link")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            final Player player = (Player) sender;
            final String tableSpec = args[1];
            for (String part : tableSpec.split(",")) {
                if (plugin.getLootManager().getTable(part.trim()) == null) {
                    messages.send(sender, "command.not-found", "table", part.trim());
                    return true;
                }
            }
            if (SearchPoint.canonicalTable(tableSpec).isEmpty()) {
                messages.send(sender, "command.link-failed");
                return true;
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
                            && !com.xrsearch.hook.ItemsAdderHook.isCustomBlock(block)
                            && !com.xrsearch.hook.CraftEngineHook.isCustomBlock(block)) {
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
            return true;
        }
        if (sub.equals("unlink")) {
            if (!require(sender, "xrsearch.command.unlink")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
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
            return true;
        }
        if (sub.equals("auto")) {
            if (!require(sender, "xrsearch.command.link")) {
                return true;
            }
            if (!(sender instanceof Player)) {
                messages.send(sender, "general.player-only");
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            final String tableSpec = args[1];
            for (String part : tableSpec.split(",")) {
                if (plugin.getLootManager().getTable(part.trim()) == null) {
                    messages.send(sender, "command.not-found", "table", part.trim());
                    return true;
                }
            }
            if (SearchPoint.canonicalTable(tableSpec).isEmpty()) {
                messages.send(sender, "command.link-failed");
                return true;
            }
            int radius = args.length > 2 ? Text.parseInt(args[2], 10) : 10;
            final int safeRadius = Math.max(1, Math.min(32, radius));
            final Player player = (Player) sender;
            messages.send(sender, "command.auto-start", "radius", String.valueOf(safeRadius));
            runOnPlayerThread(player, new Runnable() {
                @Override
                public void run() {
                    if (!player.isOnline()) {
                        return;
                    }
                    int count = plugin.getSearchManager().autoLink(
                            player.getLocation().getBlock(), safeRadius, tableSpec);
                    messages.send(player, "command.auto-done", "count", String.valueOf(count));
                }
            });
            return true;
        }
        if (sub.equals("add")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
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
            return true;
        }
        if (sub.equals("remove")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            if (args.length < 3) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            int index = Text.parseInt(args[2], -1);
            if (index < 1 || index > table.getEntries().size()) {
                messages.send(sender, "command.entry-index-invalid", "input", args[2]);
                return true;
            }
            table.removeEntry(index - 1);
            plugin.getLootManager().save(table);
            messages.send(sender, "command.entry-removed", "index", String.valueOf(index));
            return true;
        }
        if (sub.equals("money") || sub.equals("exp") || sub.equals("time") || sub.equals("cost")
                || sub.equals("rolls") || sub.equals("searchtime") || sub.equals("permission")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            handleSetting(sender, sub, args);
            return true;
        }
        if (sub.equals("global") || sub.equals("autoloot") || sub.equals("break") || sub.equals("round")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            if (args.length < 2) {
                messages.send(sender, "general.unknown-command");
                return true;
            }
            LootTable table = plugin.getLootManager().getTable(args[1]);
            if (table == null) {
                messages.send(sender, "command.not-found", "table", args[1]);
                return true;
            }
            if (sub.equals("global")) {
                boolean value = args.length >= 3 ? parseBoolean(args[2], table.isGlobal()) : !table.isGlobal();
                if (args.length >= 3 && !isBoolean(args[2])) {
                    messages.send(sender, "general.invalid-number", "input", args[2]);
                    return true;
                }
                table.setGlobal(value);
                messages.send(sender, "command.global-set", "table", table.getName(),
                        "value", table.isGlobal() ? "全局共享" : "个人独立");
            } else if (sub.equals("autoloot")) {
                boolean value = args.length >= 3 ? parseBoolean(args[2], table.isAutoLoot()) : !table.isAutoLoot();
                if (args.length >= 3 && !isBoolean(args[2])) {
                    messages.send(sender, "general.invalid-number", "input", args[2]);
                    return true;
                }
                table.setAutoLoot(value);
                messages.send(sender, "command.autoloot-set", "table", table.getName(),
                        "value", table.isAutoLoot() ? "开启" : "关闭");
            } else if (sub.equals("round")) {
                boolean value = args.length >= 3 ? parseBoolean(args[2], table.isRoundDown()) : !table.isRoundDown();
                if (args.length >= 3 && !isBoolean(args[2])) {
                    messages.send(sender, "general.invalid-number", "input", args[2]);
                    return true;
                }
                table.setRoundDown(value);
                messages.send(sender, "command.round-set", "table", table.getName(),
                        "value", table.isRoundDown() ? "开启" : "关闭");
            } else {
                boolean value = args.length >= 3 ? parseBoolean(args[2], table.isBreakBlock()) : !table.isBreakBlock();
                if (args.length >= 3 && !isBoolean(args[2])) {
                    messages.send(sender, "general.invalid-number", "input", args[2]);
                    return true;
                }
                table.setBreakBlock(value);
                messages.send(sender, "command.break-set", "table", table.getName(),
                        "value", table.isBreakBlock() ? "开启" : "关闭");
            }
            plugin.getLootManager().save(table);
            return true;
        }
        if (sub.equals("condition") || sub.equals("command") || sub.equals("collection")
                || sub.equals("message")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            handleList(sender, sub, args);
            return true;
        }
        if (sub.equals("tier")) {
            if (!require(sender, "xrsearch.command.manage")) {
                return true;
            }
            handleTier(sender, args);
            return true;
        }
        if (sub.equals("give")) {
            if (!require(sender, "xrsearch.command.give")) {
                return true;
            }
            handleGive(sender, args);
            return true;
        }
        if (sub.equals("aniget") || sub.equals("anigive")) {
            if (!require(sender, "xrsearch.command.give")) {
                return true;
            }
            handleAniGive(sender, args, sub.equals("anigive"));
            return true;
        }
        if (sub.equals("compat")) {
            if (!require(sender, "xrsearch.command.info")) {
                return true;
            }
            if (args.length >= 2 && args[1].equalsIgnoreCase("backup-list")) {
                if (!require(sender, "xrsearch.command.backup")) {
                    return true;
                }
                handleBackup(sender, new String[]{"backup", "list"});
                return true;
            }
            if (args.length >= 3 && args[1].equalsIgnoreCase("rollback")) {
                if (!require(sender, "xrsearch.command.backup")) {
                    return true;
                }
                handleBackup(sender, new String[]{"backup", "restore", args[2]});
                return true;
            }
            handleCompat(sender);
            return true;
        }
        if (sub.equals("backup")) {
            if (!require(sender, "xrsearch.command.backup")) {
                return true;
            }
            handleBackup(sender, args);
            return true;
        }
        if (sub.equals("reset")) {
            if (!require(sender, "xrsearch.command.reset")) {
                return true;
            }
            handleReset(sender, args);
            return true;
        }
        if (sub.equals("points")) {
            if (!require(sender, "xrsearch.command.list")) {
                return true;
            }
            handlePoints(sender, args);
            return true;
        }
        if (sub.equals("clean")) {
            if (!require(sender, "xrsearch.command.clean")) {
                return true;
            }
            long cleanBefore = System.currentTimeMillis() - 30L * 24L * 3600L * 1000L;
            // 一次性/超长冷却点位的旧记录不能被“清理过期数据”误删，先做保守保护。
            int cleaned = plugin.getStorage().clean(cleanBefore,
                    plugin.getSearchManager().preserveKeysForClean(cleanBefore));
            int invalid = plugin.getSearchManager().cleanInvalid();
            messages.send(sender, "command.cleaned", "count", String.valueOf(cleaned));
            if (invalid > 0) {
                messages.send(sender, "command.cleaned-invalid", "count", String.valueOf(invalid));
            }
            return true;
        }

        messages.send(sender, "general.unknown-command");
        return true;
    }

    // ============================================================
    //  子命令实现
    // ============================================================

    private void listTables(CommandSender sender) {
        Messages messages = plugin.getMessages();
        List<LootTable> tables = new ArrayList<LootTable>(plugin.getLootManager().getTables());
        // 表存放在并发容器里，遍历顺序随机；按名字排序保证每次输出一致，便于对比与截图。
        Collections.sort(tables, TABLE_NAME_ORDER);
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

    private void sendInfoLine(CommandSender sender, String key, String value) {
        plugin.getMessages().sendRaw(sender, "command.info-line", "key", key, "value", value);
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
            String ceItem = com.xrsearch.hook.CraftEngineHook.getCustomItemId(hand);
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
            ItemStack preview = com.xrsearch.hook.CraftEngineHook.createItem(id, 1, player);
            if (preview == null) {
                messages.send(sender, "command.entry-invalid-item", "input", id);
                return;
            }
            int previewLimit = 64;
            try {
                previewLimit = Math.max(1, Math.min(64, preview.getMaxStackSize()));
            } catch (Throwable ignored) {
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
            } catch (Throwable ignored) {
                stackLimit = 64;
            }
            int amount = args.length > 4
                    ? Math.max(1, Math.min(stackLimit, Text.parseInt(args[4], 1))) : 1;
            double weight = args.length > 5 ? Text.parseDouble(args[5], 10.0D) : 10.0D;
            short data = MaterialCompat.dataOf(args[3]);
            ItemStack item;
            try {
                item = Compat.isAtLeast(13) ? new ItemStack(material, amount) : new ItemStack(material, amount, data);
            } catch (Throwable ignored) {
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

    /** 备份、列出或恢复 config/loot/points；数据库需停服备份。 */
    private void handleBackup(CommandSender sender, String[] args) {
        Messages messages = plugin.getMessages();
        String action = args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "create";
        if (action.equals("list")) {
            List<String> backups = com.xrsearch.util.BackupUtil.list(plugin);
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
            if (!com.xrsearch.util.BackupUtil.isSafeName(args[2])) {
                messages.send(sender, "command.backup-invalid", "name", args[2]);
                return;
            }
            final CommandSender backupSender = sender;
            final String backupName = args[2];
            Runnable restoreTask = new Runnable() {
                @Override
                public void run() {
                    if (!com.xrsearch.util.BackupUtil.restore(plugin, backupName)) {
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
            String name = com.xrsearch.util.BackupUtil.create(plugin);
            messages.send(sender, "command.backup-created", "name", name);
        } catch (Throwable exception) {
            messages.send(sender, "command.backup-failed", "error", exception.getMessage());
        }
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
                "Vault=" + onOff(com.xrsearch.hook.VaultHook.isEnabled())
                        + " PAPI=" + onOff(com.xrsearch.hook.PlaceholderHook.isEnabled())
                        + " WG=" + onOff(com.xrsearch.hook.WorldGuardHook.isEnabled())
                        + " CE=" + onOff(com.xrsearch.hook.CraftEngineHook.isEnabled())
                        + " IA=" + onOff(com.xrsearch.hook.ItemsAdderHook.isEnabled()));
    }

    private String onOff(boolean value) {
        return value ? "开" : "关";
    }

    private boolean isBoolean(String text) {
        return text != null && (text.equalsIgnoreCase("true") || text.equalsIgnoreCase("false")
                || text.equalsIgnoreCase("on") || text.equalsIgnoreCase("off")
                || text.equalsIgnoreCase("yes") || text.equalsIgnoreCase("no"));
    }

    private boolean parseBoolean(String text, boolean fallback) {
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
        final int times = args.length > 3
                ? Math.max(1, Math.min(100, Text.parseInt(args[3], 1))) : 1;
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
                    com.xrsearch.loot.LootGranter.give(plugin, giveTarget, result);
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
            int count = plugin.getSearchManager().resetPlayer(target, tableName);
            messages.send(sender, "command.reset-done",
                    "target", target.getName(), "table", tableName);
            messages.send(sender, "command.cleaned", "count", String.valueOf(count));
            return;
        }
        int count = plugin.getSearchManager().resetTable(tableName);
        if (tableName.equalsIgnoreCase("all")) {
            // resetTable 只删除当前已知点位的记录；数据库里可能还有已删除点位的孤儿记录，
            // 这里一并清空，并把实际删除数量合并进提示。
            count += plugin.getStorage().clearAll();
        }
        messages.send(sender, "command.reset-done", "target", "全体玩家", "table", tableName);
        messages.send(sender, "command.cleaned", "count", String.valueOf(count));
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
        Collections.sort(matched, POINT_ORDER);
        // 标题必须先输出；列表很长时，标题在末尾会让管理员以为命令没有响应。
        messages.send(sender, "command.points-header", "count", String.valueOf(matched.size()));
        for (SearchPoint point : matched) {
            messages.sendRaw(sender, "command.info-line",
                    "key", point.shortText(),
                    "value", point.getTable() + (point.getTier().isEmpty() ? "" : " &8[" + point.getTier() + "]"));
        }
    }

    private double parseDouble(String text, double defaultValue) {
        try {
            return Double.parseDouble(text);
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private void sendHelp(CommandSender sender, int requestedPage) {
        Messages messages = plugin.getMessages();
        List<String[]> visible = new ArrayList<String[]>();
        boolean admin = sender.hasPermission("xrsearch.admin");
        for (String[] line : HELP) {
            // 总权限 xrsearch.admin 的子权限在大多数权限插件里会展开；这里再显式判断一次，
            // 避免某些只返回精确节点、不展开 children 的权限实现把管理员帮助裁掉。
            if (line[2].isEmpty() || admin || sender.hasPermission(line[2])) {
                visible.add(line);
            }
        }
        int perPage = 10;
        int pages = Math.max(1, (visible.size() + perPage - 1) / perPage);
        int page = Math.max(1, Math.min(pages, requestedPage));
        messages.sendRaw(sender, "command.help-header");
        int from = (page - 1) * perPage;
        int to = Math.min(visible.size(), from + perPage);
        for (int i = from; i < to; i++) {
            String[] line = visible.get(i);
            messages.sendRaw(sender, "command.help-line",
                    "usage", "/xrs " + line[0],
                    "desc", line[1]);
        }
        messages.sendRaw(sender, "command.help-page",
                "page", String.valueOf(page), "pages", String.valueOf(pages));
        if (page < pages) {
            messages.sendRaw(sender, "command.help-next",
                    "page", String.valueOf(page + 1));
        }
        messages.sendRaw(sender, "command.help-footer");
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
        com.xrsearch.web.WebEditorServer web = plugin.getWebEditor();
        sender.sendMessage(Text.color("&7网页编辑器: &f"
                + (web != null && web.isRunning() ? "运行中" : "未运行")
                + " &8| &7地址: &f" + (web != null && web.isRunning() ? web.url() : "无")));
    }

    private boolean require(CommandSender sender, String permission) {
        if (sender.hasPermission(permission) || sender.hasPermission("xrsearch.admin")) {
            return true;
        }
        plugin.getMessages().send(sender, "general.no-permission");
        return false;
    }

    // ============================================================
    //  Tab 补全
    // ============================================================

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> result = new ArrayList<String>();
        if (args == null || args.length == 0) {
            return result;
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            String[] subcommands = {"help", "list", "info", "create", "make", "delete", "rename", "copy",
                    "edit", "editor", "link", "unlink", "auto", "add", "remove", "money", "exp", "time",
                    "global", "autoloot", "break", "cost", "rolls", "searchtime", "permission", "tier",
                    "round", "condition", "command", "message", "collection", "give", "aniget", "anigive",
                    "compat", "backup", "status", "migrate", "reset", "points", "clean", "reload",
                    "version", "spill", "test", "touch"};
            for (String sub : subcommands) {
                if (sub.startsWith(prefix)) {
                    result.add(sub);
                }
            }
            return result;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (args.length == 2) {
            if (sub.equals("give") || sub.equals("anigive")) {
                for (Player player : Bukkit.getOnlinePlayers()) {
                    if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                        result.add(player.getName());
                    }
                }
                return result;
            }
            if (sub.equals("backup")) {
                result.add("list");
                result.add("restore");
                return result;
            }
            if (sub.equals("reset")) {
                result.add("all");
                for (Player player : Bukkit.getOnlinePlayers()) {
                    if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                        result.add(player.getName());
                    }
                }
                return result;
            }
            for (String name : plugin.getLootManager().getNames()) {
                if (name.toLowerCase(Locale.ROOT).startsWith(args[1].toLowerCase(Locale.ROOT))) {
                    result.add(name);
                }
            }
            return result;
        }
        if (args.length == 3) {
            if (sub.equals("backup") && args[1].equalsIgnoreCase("restore")) {
                for (String name : com.xrsearch.util.BackupUtil.list(plugin)) {
                    if (name.toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))) {
                        result.add(name);
                    }
                }
                return result;
            }
            if (sub.equals("give") || sub.equals("anigive")) {
                for (String name : plugin.getLootManager().getNames()) {
                    if (name.toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))) {
                        result.add(name);
                    }
                }
                return result;
            }
            if (sub.equals("add")) {
                result.add("hand");
                result.add("item");
                result.add("ce");
                result.add("money");
                result.add("exp");
                result.add("command");
                result.add("message");
                return result;
            }
            if (sub.equals("condition") || sub.equals("command") || sub.equals("collection")
                    || sub.equals("message")) {
                result.add("add");
                result.add("remove");
                return result;
            }
            if (sub.equals("reset")) {
                for (Player player : Bukkit.getOnlinePlayers()) {
                    if (player.getName().toLowerCase(Locale.ROOT).startsWith(args[2].toLowerCase(Locale.ROOT))) {
                        result.add(player.getName());
                    }
                }
                return result;
            }
            if (sub.equals("permission")) {
                result.add("none");
                return result;
            }
            if (sub.equals("tier")) {
                LootTable table = plugin.getLootManager().getTable(args[1]);
                if (table != null) {
                    for (int i = 1; i <= table.getEntries().size(); i++) {
                        result.add(String.valueOf(i));
                    }
                }
                return result;
            }
        }
        if (args.length == 4 && sub.equals("tier")) {
            result.add("auto");
            result.add("COMMON");
            result.add("UNCOMMON");
            result.add("RARE");
            result.add("EPIC");
            result.add("LEGENDARY");
            return result;
        }
        if (args.length == 4 && sub.equals("add") && args[2].equalsIgnoreCase("item")) {
            for (Material material : Material.values()) {
                if (material.name().toLowerCase(Locale.ROOT).startsWith(args[3].toLowerCase(Locale.ROOT))) {
                    result.add(material.name());
                    if (result.size() >= 30) {
                        break;
                    }
                }
            }
            return result;
        }
        if (args.length == 4 && (sub.equals("condition") || sub.equals("command")
                || sub.equals("collection") || sub.equals("message"))) {
            if (args[2].equalsIgnoreCase("remove")) {
                LootTable table = plugin.getLootManager().getTable(args[1]);
                if (table != null) {
                    List<String> list = sub.equals("condition") ? table.getConditions()
                            : sub.equals("command") ? table.getCommands()
                            : sub.equals("message") ? table.getMessages() : table.getCollections();
                    for (int i = 1; i <= list.size(); i++) {
                        result.add(String.valueOf(i));
                    }
                }
            }
            return result;
        }
        return result;
    }

    /** Folia 下把命令反馈投递回发送者所在区域线程；控制台发送不需要切换。 */
    private void sendToSender(final CommandSender sender, final String path, final String... replacements) {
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
    private void runOnPlayerThread(Player player, Runnable task) {
        if (player == null || task == null) {
            return;
        }
        if (Compat.isFolia()) {
            Scheduler.runFor(player, task);
        } else {
            task.run();
        }
    }

}
