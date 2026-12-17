package com.xrsearch.listener;

import com.xrsearch.XrSearch;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.search.SearchSession;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.hook.ItemsAdderHook;
import com.xrsearch.hook.WorldGuardHook;
import org.bukkit.event.Event;
import com.xrsearch.compat.Scheduler;

/**
 * 玩家事件监听。
 * <p>
 * 负责：
 * <ul>
 *   <li>右键已绑定容器打开搜刮界面</li>
 *   <li>玩家受伤时打断搜索</li>
 *   <li>玩家退出时清理会话</li>
 * </ul>
 */
public class PlayerListener implements Listener {

    private final XrSearch plugin;
    /** SearchManager 在插件生命周期内不会替换，监听器构造时缓存一次即可。 */
    private final SearchManager searchManager;

    public PlayerListener(XrSearch plugin) {
        this.plugin = plugin;
        this.searchManager = plugin.getSearchManager();
    }

    /**
     * 交互统一放到 MONITOR 处理：领地、锁箱、保护插件通常在 HIGHEST 取消交互，
     * 若在 HIGH 阶段就打开搜刮界面，会出现“事件已被取消但搜刮已经启动”的绕过。
     * MONITOR 是最后一个优先级，且 ignoreCancelled=true，被保护插件取消的交互不会进入这里。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        // 纯容器搜刮：只处理右键方块，右键空气/手持物品直接返回，减少无意义事件开销。
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        SettingsSnapshot settings = plugin.getSettings();
        if (settings.debug) {
            settings.debug("交互事件: 玩家=" + event.getPlayer().getName()
                    + " 方块=" + event.getClickedBlock()
                    + " 已取消=" + event.isCancelled());
        }
        Block block = event.getClickedBlock();
        if (block == null || block.getType() == Material.AIR) {
            return;
        }
        SearchPoint point = searchManager.getPoint(block);
        // 世界编辑可能把已绑定的箱子替换成石头/空气，只留下一个同坐标的旧点位。
        // 这种点位不能再响应右键；CE/IA 自定义方块仍按各自挂钩识别。
        if (point != null && !point.isVirtual() && !isBoundBlockStillValid(block, settings)) {
            point = null;
        }
        // 未配置 CE/IA 自动绑定时，无需为普通方块调用两个软依赖的反射查询。
        if (point == null && settings.craftEngineAutoLink.isEmpty()
                && settings.itemsAdderAutoLink.isEmpty()) {
            return;
        }
        // CraftEngine 优先：CE 方块底层可能是原版蘑菇块/音符盒，
        // 避免被 ItemsAdder 的兼容判断误认成 IA 方块。
        if (point == null) {
            String autoTable = CraftEngineHook.tableFor(block);
            if (autoTable != null && autoTableExists(autoTable)) {
                point = SearchPoint.virtual("ce:" + block.getWorld().getName() + ":"
                                + block.getX() + ":" + block.getY() + ":" + block.getZ(),
                        block.getLocation().add(0.5D, 0.5D, 0.5D), autoTable, false);
            }
        }
        if (point == null) {
            String autoTable = ItemsAdderHook.tableFor(block);
            if (autoTable != null && autoTableExists(autoTable)) {
                point = SearchPoint.virtual("ia:" + block.getWorld().getName() + ":"
                                + block.getX() + ":" + block.getY() + ":" + block.getZ(),
                        block.getLocation().add(0.5D, 0.5D, 0.5D), autoTable, false);
            }
        }
        if (point == null) {
            return;
        }
        if (!WorldGuardHook.canBuild(event.getPlayer(), block)) {
            // 即使领地拒绝，也必须拦下原版开箱；否则玩家能绕过搜刮直接打开箱子。
            event.setCancelled(true);
            event.setUseInteractedBlock(Event.Result.DENY);
            event.setUseItemInHand(Event.Result.DENY);
            plugin.getMessages().send(event.getPlayer(), "search.failed");
            return;
        }
        // 阻止原版箱子打开 / 方块放置
        event.setCancelled(true);
        event.setUseInteractedBlock(Event.Result.DENY);
        event.setUseItemInHand(Event.Result.DENY);

        Player player = event.getPlayer();
        SearchSession existing = searchManager.getSession(player);
        if (existing != null) {
            plugin.getMessages().send(player, "search.already-open");
            return;
        }
        // 放到下一 tick 打开界面：
        // 1.8 在事件处理过程中直接 openInventory 会被原版开箱逻辑覆盖
        final Player targetPlayer = player;
        final SearchPoint targetPoint = point;
        Scheduler.runFor(targetPlayer, new Runnable() {
            @Override
            public void run() {
                if (targetPlayer.isOnline()) {
                    searchManager.startSearch(targetPlayer, targetPoint);
                }
            }
        });
    }

    /**
     * CE/IA 自动绑定的目标表必须真实存在；配置写错时不能生成一个右键必然打不开的虚拟点位。
     * 支持与其他绑定相同的逗号多表格式。
     */
    private boolean autoTableExists(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return false;
        }
        for (String name : canonical.split(",")) {
            if (plugin.getLootManager().getTable(name) == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * 物理点位只对“仍然是可搜刮方块”的当前方块生效。
     * 普通容器看 allowed-blocks；CE/IA 自定义方块由各自挂钩识别。
     */
    private boolean isBoundBlockStillValid(Block block, SettingsSnapshot settings) {
        if (settings.isAllowedBlock(block.getType())) {
            return true;
        }
        return CraftEngineHook.isCustomBlock(block)
                || ItemsAdderHook.isCustomBlock(block);
    }

    /**
     * 受伤打断搜索。
     * <p>
     * 必须忽略已被其它插件取消的伤害：领地保护、PvP 保护或无敌状态取消伤害时，
     * 玩家实际没有掉血，不能因此打断搜刮并扣除冷却。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player)) {
            return;
        }
        Player player = (Player) event.getEntity();
        searchManager.handleDamage(player, event.getFinalDamage());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        searchManager.handlePlayerQuit(event.getPlayer());
        plugin.getChatInput().cancel(event.getPlayer());
    }

    @EventHandler
    public void onKick(org.bukkit.event.player.PlayerKickEvent event) {
        searchManager.handlePlayerQuit(event.getPlayer());
        plugin.getChatInput().cancel(event.getPlayer());
    }
}
