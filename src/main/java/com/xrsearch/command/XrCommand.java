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
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import com.xrsearch.util.BackupUtil;

/**
 * 主命令处理器。
 * <p>
 * 所有子命令都在这里分发，同时负责 Tab 补全。
 * 主命令：/xrs；兼容别名：/xrsearch
 */
public final class XrCommand implements CommandExecutor, TabCompleter {

    private final XrSearchContext plugin;
    /** 子命令注册表：键为小写子命令名/别名，值携带权限与处理函数。 */
    private final java.util.Map<String, SubCommandEntry> subcommands = new java.util.HashMap<String, SubCommandEntry>();

    private interface SubCommandHandler {
        void handle(CommandSender sender, String[] args, String sub);
    }

    private static final class SubCommandEntry {
        final String permission;
        final SubCommandHandler handler;

        SubCommandEntry(String permission, SubCommandHandler handler) {
            this.permission = permission;
            this.handler = handler;
        }
    }

    private void register(String permission, SubCommandHandler handler, String... names) {
        SubCommandEntry entry = new SubCommandEntry(permission, handler);
        for (String name : names) {
            subcommands.put(name, entry);
        }
    }

    /** 表名排序器：无状态、可复用，避免每条 /xrs list 都新建一个匿名比较器。 */
    static final Comparator<LootTable> TABLE_NAME_ORDER = new Comparator<LootTable>() {
        @Override
        public int compare(LootTable left, LootTable right) {
            return left.getName().compareToIgnoreCase(right.getName());
        }
    };
    /** 点位排序器：按坐标文本排序，保证 /xrs points list 输出稳定可复现。 */
    static final Comparator<SearchPoint> POINT_ORDER = new Comparator<SearchPoint>() {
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
            {"claims list", "列出待人工对账的领奖记录（含状态与退款前余额）", "xrsearch.command.claims"},
            {"claims refund <op>", "人工对账：确认已扣费并退款一次（WITHDRAWING/PAID）", "xrsearch.command.claims"},
            {"claims writeoff <op>", "人工对账：核销（确认未扣费，不退款）", "xrsearch.command.claims"},
            {"claims confirm-credited <op>", "人工核对：provider TRUE/无回执才可补 REFUNDED 终态（FALSE 拒绝，不再加款）", "xrsearch.command.claims"},
            {"claims confirm-not-credited <op>", "人工核对：新显式授权（落盘 attempt+1、fsync 结果并审计）最多调用一次 deposit", "xrsearch.command.claims"},
            {"claims confirm-attempt-failed <op> <理由>", "独立人工核对：记录未决 attempt 明确未入账（REFUND_RETRY_FAILED，不调用 Vault）", "xrsearch.command.claims"},
            {"test <表>", "调试：模拟一次搜刮（不记冷却）", "xrsearch.command.debug"},
            {"touch", "调试：模拟右键最近搜刮点", "xrsearch.command.debug"},
            {"reload", "重载配置与战利品表", "xrsearch.command.reload"},
            {"version", "查看版本与兼容信息", ""}
    };


    public XrCommand(XrSearchContext plugin) {
        this.plugin = plugin;
        TableCommandModule table = new TableCommandModule(plugin, this);
        PlayerCommandModule player = new PlayerCommandModule(plugin, this);
        AdminCommandModule admin = new AdminCommandModule(plugin, this);
        register("", admin::version, "version");
        register("xrsearch.command.reload", admin::reload, "reload");
        register("xrsearch.command.info", admin::status, "status");
        register("xrsearch.command.migrate", admin::migrate, "migrate");
        register("xrsearch.command.list", table::list, "list");
        register("xrsearch.command.create", table::create, "create");
        register("xrsearch.command.delete", table::delete, "delete");
        register("xrsearch.command.manage", table::renameOrCopy, "rename", "copy");
        register("xrsearch.command.info", table::info, "info");
        register("xrsearch.command.edit", table::edit, "edit");
        register("xrsearch.command.edit", table::editor, "editor");
        register("xrsearch.command.debug", player::test, "test", "simulate");
        register("xrsearch.command.debug", player::touch, "touch");
        register("xrsearch.command.spill", player::spill, "spill");
        register("xrsearch.command.link", player::link, "link");
        register("xrsearch.command.unlink", player::unlink, "unlink");
        register("xrsearch.command.link", player::auto, "auto");
        register("xrsearch.command.manage", table::add, "add");
        register("xrsearch.command.manage", table::remove, "remove");
        register("xrsearch.command.manage", table::setting, "money", "exp", "time", "cost", "rolls", "searchtime", "permission");
        register("xrsearch.command.manage", table::toggle, "global", "autoloot", "break", "round");
        register("xrsearch.command.manage", table::listEdit, "condition", "command", "collection", "message");
        register("xrsearch.command.manage", table::tier, "tier");
        register("xrsearch.command.give", player::give, "give");
        register("xrsearch.command.give", player::anigive, "aniget", "anigive");
        register("xrsearch.command.info", admin::compat, "compat");
        register("xrsearch.command.backup", admin::backup, "backup");
        register("xrsearch.command.reset", player::reset, "reset");
        register("xrsearch.command.list", player::points, "points");
        register("xrsearch.command.clean", admin::clean, "clean");
        register("xrsearch.command.claims", admin::claims, "claims");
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
        SubCommandEntry entry = subcommands.get(sub);
        if (entry == null) {
            plugin.getMessages().send(sender, "general.unknown-command");
            return true;
        }
        if (entry.permission != null && !entry.permission.isEmpty()
                && !require(sender, entry.permission)) {
            return true;
        }
        entry.handler.handle(sender, args, sub);
        return true;
    }


    private void sendHelp(CommandSender sender, int requestedPage) {
        Messages messages = plugin.getMessages();
        List<String[]> visible = new ArrayList<String[]>();
        boolean admin = sender instanceof ConsoleCommandSender || sender.hasPermission("xrsearch.admin");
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

    private boolean trustedConsole(CommandSender sender) {
        return sender instanceof ConsoleCommandSender;
    }

    private boolean require(CommandSender sender, String permission) {
        if (trustedConsole(sender)
                || sender.hasPermission(permission) || sender.hasPermission("xrsearch.admin")) {
            return true;
        }
        plugin.getMessages().send(sender, "general.no-permission");
        return false;
    }

    /** Tab 补全权限过滤：与 onCommand 的 require 保持同一规则（含 xrsearch.admin 通配）。 */
    private boolean canUseSubCommand(CommandSender sender, String sub) {
        String permission;
        if ("help".equals(sub)) {
            permission = "";
        } else if ("make".equals(sub)) {
            SubCommandEntry create = subcommands.get("create");
            permission = create == null ? null : create.permission;
        } else {
            SubCommandEntry entry = subcommands.get(sub);
            if (entry == null) {
                return false;
            }
            permission = entry.permission;
        }
        if (permission == null || permission.isEmpty()) {
            return true;
        }
        if (sender == null) {
            // 兼容无发送者的内部/旧测试调用；真实命令入口 sender 永不为 null。
            return true;
        }
        return trustedConsole(sender)
                || sender.hasPermission(permission) || sender.hasPermission("xrsearch.admin");
    }

    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> result = new ArrayList<String>();
        if (args == null || args.length == 0) {
            return result;
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            // 直接从注册表派生候选，再按该子命令注册的权限过滤；避免硬编码列表与真实命令/权限漂移。
            List<String> candidates = new ArrayList<String>(subcommands.keySet());
            candidates.add("help");
            if (!subcommands.containsKey("make")) {
                // make 是 create 的兼容别名；注册表里没有单独条目，权限复用 create。
                candidates.add("make");
            }
            Collections.sort(candidates);
            for (String candidate : candidates) {
                if (!candidate.startsWith(prefix)) {
                    continue;
                }
                if (!canUseSubCommand(sender, candidate)) {
                    continue;
                }
                result.add(candidate);
            }
            return result;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if ("help".equals(sub)) {
            return result;
        }
        SubCommandEntry topEntry = subcommands.get("make".equals(sub) ? "create" : sub);
        if (topEntry == null || !canUseSubCommand(sender, sub)) {
            return result;
        }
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
                for (String name : BackupUtil.list(plugin)) {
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
}
