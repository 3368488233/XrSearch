package com.xrsearch.listener;

import com.xrsearch.XrSearch;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.search.SearchPoint;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.inventory.InventoryHolder;

import java.util.Iterator;
import java.util.List;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.hook.ItemsAdderHook;
import org.bukkit.block.DoubleChest;

/**
 * 搜刮点保护监听。
 * <p>
 * 只负责保护已绑定的箱子与 CraftEngine / ItemsAdder 自动绑定的自定义方块，
 * 1.4.0 起只负责搜刮点保护，不处理任何战利品生成或红石逻辑。
 */
public class BlockListener implements Listener {

    private final XrSearch plugin;

    public BlockListener(XrSearch plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        SettingsSnapshot settings = plugin.getSettings();
        SearchPoint point = plugin.getSearchManager().getPoint(event.getBlock());
        if (point == null) {
            if (!isAutoLinkedBlock(event.getBlock(), settings)) {
                return;
            }
            Player autoPlayer = event.getPlayer();
            if (settings.adminBreak && autoPlayer.isSneaking()
                    && (autoPlayer.hasPermission("xrsearch.admin")
                    || autoPlayer.hasPermission("xrsearch.command.unlink"))) {
                // CE/IA 自动绑定点没有 points.yml 记录，拆除后要清掉虚拟冷却键。
                // 延后一 tick：若更高优先级插件取消了破坏，方块仍在，不能提前清映射。
                final Block broken = event.getBlock();
                final String ceKey = virtualKey("ce:", broken);
                final String iaKey = virtualKey("ia:", broken);
                // CE/IA 自动点位没有 points.yml 记录，但同样可能在搜刮中；
                // 拆除前检查两个虚拟键，避免会话结束找不到映射而丢失冷却。
                if (plugin.getSearchManager().hasActiveSessionAt(ceKey)
                        || plugin.getSearchManager().hasActiveSessionAt(iaKey)) {
                    event.setCancelled(true);
                    plugin.getMessages().send(autoPlayer, "command.unlink-busy");
                    return;
                }
                Scheduler.runLaterAt(broken.getLocation(), 1L, new Runnable() {
                    @Override
                    public void run() {
                        if (broken.getType() == Material.AIR) {
                            plugin.getSearchManager().forgetVirtual(ceKey);
                            plugin.getSearchManager().forgetVirtual(iaKey);
                        }
                    }
                });
                return;
            }
            event.setCancelled(true);
            plugin.getMessages().send(autoPlayer, "search.protected");
            return;
        }
        Player player = event.getPlayer();
        if (settings.adminBreak && player.isSneaking()
                && (player.hasPermission("xrsearch.admin")
                || player.hasPermission("xrsearch.command.unlink"))) {
            // 正在搜刮时拆除点位会让会话结算到一半：奖励已发、冷却写不回去。
            // 与 /xrs unlink 一样直接拒绝，等玩家关闭界面后再拆。
            if (plugin.getSearchManager().hasActiveSessionAt(point.key())) {
                event.setCancelled(true);
                plugin.getMessages().send(player, "command.unlink-busy");
                return;
            }
            // 管理员潜行破坏 = 拆除搜刮点；同样延后，避免保护插件取消后点位先被删。
            final Block broken = event.getBlock();
            final Player breaker = player;
            final SearchPoint boundPoint = point;
            Scheduler.runLaterAt(broken.getLocation(), 1L, new Runnable() {
                @Override
                public void run() {
                    if (broken.getType() == Material.AIR
                            && plugin.getSearchManager().unlinkPoint(boundPoint)) {
                        plugin.getMessages().send(breaker, "command.unlinked");
                    }
                }
            });
            return;
        }
        event.setCancelled(true);
        plugin.getMessages().send(player, "search.protected");
    }

    private static String virtualKey(String prefix, Block block) {
        return prefix + block.getWorld().getName() + ":"
                + block.getX() + ":" + block.getY() + ":" + block.getZ();
    }

    /** 是否是 CE / IA 自动绑定的自定义方块 */
    private boolean isAutoLinkedBlock(Block block) {
        return isAutoLinkedBlock(block, plugin.getSettings());
    }

    /** 复用调用方已经取到的配置快照，避免爆炸/活塞循环里每个方块读一次插件配置。 */
    private boolean isAutoLinkedBlock(Block block, SettingsSnapshot settings) {
        if (block == null || settings == null) {
            return false;
        }
        // 没有配置任何自动绑定时，不必调用两个挂钩的反射查询；这在大型服的高频方块事件里是纯浪费。
        if (settings.craftEngineAutoLink.isEmpty() && settings.itemsAdderAutoLink.isEmpty()) {
            return false;
        }
        return CraftEngineHook.tableFor(block) != null
                || ItemsAdderHook.tableFor(block) != null;
    }

    private boolean isProtectedBlock(Block block) {
        return isProtectedBlock(block, plugin.getSettings());
    }

    private boolean isProtectedBlock(Block block, SettingsSnapshot settings) {
        if (block == null || settings == null) {
            return false;
        }
        // 爆炸/活塞/液体事件会遍历大量普通方块。先按 allowed-blocks 做廉价材质过滤，
        // 非容器方块不再拼 world:x:y:z 字符串；CE/IA 自定义方块仍交给挂钩识别。
        if (!settings.isAllowedBlock(block.getType())) {
            return isAutoLinkedBlock(block, settings);
        }
        return plugin.getSearchManager().getPoint(block) != null
                || isAutoLinkedBlock(block, settings);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        SettingsSnapshot settings = plugin.getSettings();
        if (!settings.protectBlockPlace) {
            return;
        }
        if (isProtectedBlock(event.getBlock(), settings)) {
            event.setCancelled(true);
            plugin.getMessages().send(event.getPlayer(), "search.protected");
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (plugin.getSettings().protectExplosion) {
            protectBlockList(event.blockList());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (plugin.getSettings().protectExplosion) {
            protectBlockList(event.blockList());
        }
    }

    private void protectBlockList(List<Block> blocks) {
        // 没有普通点位、也没有 CE/IA 自动绑定时，整张爆炸列表都不可能是搜刮点；
        // 直接返回，避免大爆炸时对几百个方块逐个做材质与挂钩判断。
        SettingsSnapshot settings = plugin.getSettings();
        if (plugin.getSearchManager().size() == 0
                && settings.craftEngineAutoLink.isEmpty()
                && settings.itemsAdderAutoLink.isEmpty()) {
            return;
        }
        Iterator<Block> iterator = blocks.iterator();
        while (iterator.hasNext()) {
            if (isProtectedBlock(iterator.next(), settings)) {
                iterator.remove();
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (!plugin.getSettings().protectPiston) {
            return;
        }
        SettingsSnapshot settings = plugin.getSettings();
        for (Block block : event.getBlocks()) {
            if (isProtectedBlock(block, settings)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (!plugin.getSettings().protectPiston) {
            return;
        }
        SettingsSnapshot settings = plugin.getSettings();
        for (Block block : event.getBlocks()) {
            if (isProtectedBlock(block, settings)) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onLiquid(BlockFromToEvent event) {
        SettingsSnapshot settings = plugin.getSettings();
        if (settings.protectLiquid && isProtectedBlock(event.getToBlock(), settings)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        SettingsSnapshot settings = plugin.getSettings();
        if (settings.protectFire && isProtectedBlock(event.getBlock(), settings)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent event) {
        if (!plugin.getSettings().protectHopper) {
            return;
        }
        // 源容器被抽空、目标容器被塞满都会破坏搜刮点，两端都必须检查。
        if (isProtectedInventory(event.getSource().getHolder())
                || isProtectedInventory(event.getDestination().getHolder())) {
            event.setCancelled(true);
        }
    }

    private boolean isProtectedInventory(InventoryHolder holder) {
        if (holder instanceof BlockState) {
            Block block = ((BlockState) holder).getBlock();
            return block != null && isProtectedBlock(block);
        }
        // 双箱子在 Bukkit 里的持有者是 DoubleChest，不是 BlockState。
        if (holder instanceof DoubleChest) {
            DoubleChest doubleChest = (DoubleChest) holder;
            return isProtectedInventory(doubleChest.getLeftSide())
                    || isProtectedInventory(doubleChest.getRightSide());
        }
        return false;
    }
}
