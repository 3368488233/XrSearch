package com.xrsearch.search;

import com.xrsearch.XrSearch;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.loot.ConditionChecker;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.storage.Storage;
import com.xrsearch.util.FileUtil;
import com.xrsearch.util.ItemUtil;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.Location;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * 搜刮点管理器。
 * <p>
 * 负责搜刮点的增删改查、持久化，以及冷却时间的计算。
 * 冷却分两种：
 * <ul>
 *   <li>全局模式（global: true）：整个服务器共享，记录在搜刮点上</li>
 *   <li>个人模式（global: false）：每位玩家独立，记录在 Storage 中</li>
 * </ul>
 */
abstract class SearchManagerPointLayer extends SearchManagerDataLayer {
    /** 进行中的分片自动绑定：玩家退出/取消时按 UUID 中止并回滚已加入的点位（P1-01）。 */
    private final Map<UUID, AutoLinkTask> activeAutoLinkTasks =
            new ConcurrentHashMap<UUID, AutoLinkTask>();
    /** 单个分片的最大耗时预算与方块读数预算：保证 32 半径压力下 tick 仍 <= 50ms。 */
    private static final long AUTO_LINK_SLICE_BUDGET_NANOS = 8_000_000L;
    private static final int AUTO_LINK_SLICE_BLOCKS = 384;

    /** 根据方块找搜刮点（双箱子会检查另一半） */
    public SearchPoint getPoint(Block block) {
        if (block == null || points.isEmpty()) {
            return null;
        }
        String worldName = block.getWorld().getName();
        String key = SearchPoint.keyOf(worldName, block.getX(), block.getY(), block.getZ());
        SearchPoint point = points.get(key);
        if (point != null) {
            return point;
        }
        // 双箱子 / 双陷阱箱：检查水平相邻的同类方块。
        // 邻块一定和当前方块同世界，复用世界名，避免每个邻块都做一次 getWorld().getName()。
        Material type = block.getType();
        if (type == Material.CHEST || type == Material.TRAPPED_CHEST) {
            for (int[] offset : CHEST_NEIGHBOR_OFFSETS) {
                try {
                    Block neighbor = block.getRelative(offset[0], 0, offset[1]);
                    if (neighbor.getType() != type) {
                        continue;
                    }
                    String neighborKey = SearchPoint.keyOf(worldName,
                            neighbor.getX(), neighbor.getY(), neighbor.getZ());
                    SearchPoint neighborPoint = points.get(neighborKey);
                    if (neighborPoint != null) {
                        return neighborPoint;
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerPointLayer.java:86", t);
                    // 双箱子跨区块/跨 Folia 区域时邻块可能不可读；忽略这一侧，
                    // 不能因为邻块检查异常让玩家右键直接报错。
                }
            }
        }
        return null;
    }

    /** 根据键取搜刮点 */
    public SearchPoint getPoint(String key) {
        return points.get(key);
    }

    /** 绑定一个方块 */
    public synchronized SearchPoint link(Block block, String table, String tier) {
        if (block == null || table == null || table.trim().isEmpty()) {
            return null;
        }
        table = SearchPoint.canonicalTable(table);
        if (table == null || table.isEmpty()) {
            return null;
        }
        SearchPoint previous = getPoint(block);
        // 已有点位必须原地更新，不能 new 一个新对象替换：正在进行的搜刮会话
        // 仍持有旧对象，它写入的全服冷却/计数会落在旧对象上，替换后 points.yml 丢失。
        // 但正在进行中的搜刮不能再改绑定：会话已经按旧表抽完奖，结算时却会读新表冷却。
        if (previous != null) {
            if (hasActiveSessionAt(previous.key())) {
                return null;
            }
            boolean sameTable = previous.getTable() != null
                    && previous.getTable().equalsIgnoreCase(table);
            if (!sameTable) {
                // 改绑到另一张表时，旧表的冷却记录不能继承。
                removeCooldownsQuietly(java.util.Collections.singleton(previous.key()), "清理改绑前旧冷却");
                clearFallbackForPoint(previous.key());
                previous.setGlobalResetAt(0L);
            }
            previous.setTable(table);
            previous.setTier(tier);
            points.put(previous.key(), previous);
            save();
            return previous;
        }

        SearchPoint point = new SearchPoint(block.getWorld().getName(), block.getX(), block.getY(), block.getZ(), table);
        point.setTier(tier);
        // 没有内存点位时，底层可能还留着上次解绑/崩溃前的冷却记录；重新绑定必须从干净状态开始。
        removeCooldownsQuietly(java.util.Collections.singleton(point.key()), "清理重新绑定前旧冷却");
        clearFallbackForPoint(point.key());
        points.put(point.key(), point);
        save();
        return point;
    }

    /** 解除绑定 */
    public synchronized boolean unlink(Block block) {
        SearchPoint point = getPoint(block);
        if (point == null && block != null && block.getWorld() != null) {
            // 方块已经被删成空气（管理员潜行拆除、break-block 收尾）时，
            // getPoint 的材质检查会拒绝查询；这里用坐标键兜底，
            // 否则 points.yml 会留下一个永远打不开的幽灵点位。
            point = points.get(SearchPoint.keyOf(block.getWorld().getName(),
                    block.getX(), block.getY(), block.getZ()));
        }
        if (point == null) {
            return false;
        }
        return unlinkPoint(point);
    }

    /**
     * 按点位对象解绑。方块已经被删除成空气时，调用方仍可凭事件开始时拿到的点位对象
     * 精确移除，不会误删同坐标后来重新绑定的新点位。
     */
    public synchronized boolean unlinkPoint(SearchPoint point) {
        return unlinkPointInternal(point, true);
    }

    /**
     * 会话已经完成结算并准备拆除方块时调用。
     * <p>
     * 此时会话仍在 sessions 中，普通 unlinkPoint 会以“正在搜刮”为由拒绝，
     * 导致 break-block 点位已经变成空气却继续留在 points.yml。该入口只允许
     * SearchSession 在完成流程内调用，跳过活动会话检查，但仍按对象身份精确移除。
     */
    public synchronized boolean unlinkPointAfterSession(SearchPoint point) {
        return unlinkPointInternal(point, false);
    }

    protected boolean unlinkPointInternal(SearchPoint point, boolean requireInactive) {
        if (point == null) {
            return false;
        }
        String key = point.key();
        // 正在搜刮时解绑会让会话收尾找不到点位/冷却目标；必须等会话结束。
        if (requireInactive && hasActiveSessionAt(key)) {
            return false;
        }
        if (!points.remove(key, point)) {
            return false;
        }
        clearFallbackForPoint(key);
        // 解绑后彻底删除冷却记录，避免同一坐标重新绑定时继承旧表的冷却。
        // 存储删除失败不能阻止 points.yml 落盘；旧冷却留在数据库时最多让该点
        // 暂时不可搜，管理员可用 /xrs reset 清理，不能把已经解绑的点重新写回来。
        removeCooldownsQuietly(java.util.Collections.singleton(key), "删除点位冷却");
        save();
        return true;
    }

    /** 删除某个表的绑定；多表点位只移除该表，其他表继续保留 */
    public synchronized int unlinkTable(String table) {
        // 直接 API 调用也必须保护进行中的会话；命令路径还会额外持有 beginTableDelete()
        // 的写锁，把“检查后、改绑前刚开箱”的窗口一起堵住。
        if (hasActiveSessionForTable(table)) {
            return 0;
        }
        int count = 0;
        Set<String> removedKeys = new HashSet<String>();
        Set<String> changedKeys = new HashSet<String>();
        java.util.Iterator<SearchPoint> iterator = points.values().iterator();
        while (iterator.hasNext()) {
            SearchPoint point = iterator.next();
            // getTableNames() 返回只读缓存，这里必须复制后再删
            List<String> names = new ArrayList<String>(point.getTableNames());
            boolean matched = false;
            // 倒序删除，避免为遍历再复制一份 names；只移除这一张表，副表继续保留。
            for (int nameIndex = names.size() - 1; nameIndex >= 0; nameIndex--) {
                if (names.get(nameIndex).equalsIgnoreCase(table)) {
                    names.remove(nameIndex);
                    matched = true;
                }
            }
            if (!matched) {
                continue;
            }
            if (names.isEmpty()) {
                // ConcurrentHashMap 的 values 迭代器 remove() 在部分 JDK 上不会真正删除；
                // 统一按 key+value 精确移除。
                if (points.remove(point.key(), point)) {
                    removedKeys.add(point.key());
                }
            } else {
                String oldPrimary = point.getPrimaryTable();
                point.setTable(join(names));
                // 主表被移除后，原主表的全局/个人冷却都不能继续套在新主表上。
                if (oldPrimary != null && !oldPrimary.equalsIgnoreCase(point.getPrimaryTable())) {
                    point.setGlobalResetAt(0L);
                    changedKeys.add(point.key());
                }
            }
            count++;
        }
        clearFallbackForPoints(removedKeys);
        clearFallbackForPoints(changedKeys);
        removeCooldownsQuietly(removedKeys, "删除被移除点位冷却");
        removeCooldownsQuietly(changedKeys, "删除主表变化点位冷却");
        // 虚拟点（CraftEngine/ItemsAdder 自动绑定）没有 points.yml 记录，删表时必须同步清掉映射与冷却。
        Set<String> virtualRemoved = new HashSet<String>();
        Set<String> virtualCooldownCleared = new HashSet<String>();
        java.util.Iterator<Map.Entry<String, String>> virtualIterator = points.virtualEntrySet().iterator();
        while (virtualIterator.hasNext()) {
            Map.Entry<String, String> entry = virtualIterator.next();
            String spec = entry.getValue();
            if (!specContainsTable(spec, table)) {
                continue;
            }
            String remaining = removeTableFromSpec(spec, table);
            if (remaining.isEmpty()) {
                if (points.virtualRemove(entry.getKey(), spec)) {
                    virtualRemoved.add(entry.getKey());
                    count++;
                }
                continue;
            }
            if (!points.virtualReplace(entry.getKey(), spec, remaining)) {
                continue;
            }
            count++;
            // 主表被移除后，旧主表的冷却不能继续套在剩余副表上；必须清掉该点位的全部冷却。
            String oldPrimary = primaryTableOfSpec(spec);
            String newPrimary = primaryTableOfSpec(remaining);
            if (oldPrimary == null || newPrimary == null || !oldPrimary.equalsIgnoreCase(newPrimary)) {
                virtualCooldownCleared.add(entry.getKey());
            }
        }
        clearFallbackForPoints(virtualRemoved);
        clearFallbackForPoints(virtualCooldownCleared);
        removeCooldownsQuietly(virtualRemoved, "删除被移除虚拟点冷却");
        removeCooldownsQuietly(virtualCooldownCleared, "删除主表变化虚拟点冷却");
        if (count > 0) {
            save();
        }
        return count;
    }


    /**
     * /xrs auto 的异步分片入口（P1-01）：每 tick 只在玩家区域线程读取有限方块，
     * 超过时间/数量预算立即让出线程；全部完成后再异步清理旧冷却、回主线程保存。
     * 取消或玩家退出时回滚本次已加入的内存点位且不再写盘。
     */
    public void autoLinkAsync(final Player player, final Block center, final int radiusRaw,
                              String table, final java.util.function.Consumer<Integer> done) {
        if (player == null || center == null || center.getWorld() == null
                || table == null || table.trim().isEmpty()) {
            if (done != null) {
                done.accept(0);
            }
            return;
        }
        final String canonical = SearchPoint.canonicalTable(table);
        if (canonical == null || canonical.isEmpty()) {
            if (done != null) {
                done.accept(0);
            }
            return;
        }
        final int radius = Math.max(1, Math.min(32, radiusRaw));
        final World world = center.getWorld();
        int worldMinY = 0;
        try {
            Object value = world.getClass().getMethod("getMinHeight").invoke(world);
            if (value instanceof Integer) {
                worldMinY = ((Integer) value).intValue();
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerPointLayer.java:314", t);
            // 1.8 世界最低为 0
        }
        AutoLinkTask task = new AutoLinkTask(player, world, canonical,
                center.getX() - radius, center.getX() + radius,
                Math.max(worldMinY, center.getY() - radius),
                Math.min(world.getMaxHeight() - 1, center.getY() + radius),
                center.getZ() - radius, center.getZ() + radius, done);
        AutoLinkTask previous = activeAutoLinkTasks.put(player.getUniqueId(), task);
        if (previous != null) {
            previous.cancel(false);
        }
        task.scheduleNext();
    }

    /** 取消某玩家进行中的 auto 扫描（退出/取消命令），回滚未落盘点位且不再写盘。 */
    public void cancelAutoLink(UUID playerId) {
        if (playerId == null) {
            return;
        }
        AutoLinkTask task = activeAutoLinkTasks.get(playerId);
        if (task != null) {
            task.cancel(true);
            task.finishCancelled();
        }
    }

    private final class AutoLinkTask implements Runnable {
        final Player player;
        final World world;
        final String table;
        final int minX;
        final int maxX;
        final int minY;
        final int maxY;
        final int minZ;
        final int maxZ;
        final java.util.function.Consumer<Integer> done;
        final List<String> newKeys = new ArrayList<String>();
        int x;
        int z;
        int y;
        int scanned;
        int count;
        boolean capped;
        boolean scanLimited;
        boolean cancelled;
        boolean finished;
        boolean chunkChecked;
        boolean chunkLoaded;

        AutoLinkTask(Player player, World world, String table,
                     int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                     java.util.function.Consumer<Integer> done) {
            this.player = player;
            this.world = world;
            this.table = table;
            this.minX = minX;
            this.x = minX;
            this.maxX = maxX;
            this.minY = minY;
            this.maxY = maxY;
            this.minZ = minZ;
            this.z = minZ;
            this.maxZ = maxZ;
            this.y = minY;
            this.done = done;
        }

        void scheduleNext() {
            if (cancelled || finished) {
                return;
            }
            try {
                Scheduler.TaskHandle handle = Scheduler.runLaterFor(player, this, 1L);
                if (handle == null || !handle.isScheduled()) {
                    cancel(false);
                    finishCancelled();
                }
            } catch (Throwable failure) {
                cancel(false);
                finishCancelled();
            }
        }

        @Override
        public void run() {
            if (cancelled || finished) {
                return;
            }
            if (player == null || !player.isOnline()) {
                cancel(true);
                return;
            }
            long deadline = System.nanoTime() + AUTO_LINK_SLICE_BUDGET_NANOS;
            int sliceReads = 0;
            try {
                loop:
                while (x <= maxX) {
                    if (!chunkChecked) {
                        chunkChecked = true;
                        chunkLoaded = world.isChunkLoaded(x >> 4, z >> 4);
                    }
                    if (!chunkLoaded) {
                        advanceColumn();
                        continue;
                    }
                    while (y <= maxY) {
                        if (sliceReads >= AUTO_LINK_SLICE_BLOCKS || System.nanoTime() >= deadline) {
                            break loop;
                        }
                        sliceReads++;
                        if (++scanned > MAX_AUTO_LINK_SCAN) {
                            scanLimited = true;
                            break loop;
                        }
                        Block block = world.getBlockAt(x, y, z);
                        Material type = block.getType();
                        y++;
                        if (!settings.isAllowedBlock(type)) {
                            continue;
                        }
                        if (getPoint(block) != null) {
                            continue;
                        }
                        SearchPoint point = new SearchPoint(world.getName(), x, y - 1, z, table);
                        point.setTier("");
                        points.put(point.key(), point);
                        newKeys.add(point.key());
                        count++;
                        if (count >= MAX_AUTO_LINK_POINTS) {
                            capped = true;
                            break loop;
                        }
                    }
                    advanceColumn();
                }
            } catch (Throwable exception) {
                plugin.getLogger().warning("/xrs auto 分片扫描中断，将回滚本次未落盘点位: "
                        + exception.getMessage());
                cancel(false);
                finishCancelled();
                return;
            }
            if (x <= maxX && !capped && !scanLimited) {
                scheduleNext();
                return;
            }
            finishScan();
        }

        private void advanceColumn() {
            y = minY;
            chunkChecked = false;
            chunkLoaded = false;
            z++;
            if (z > maxZ) {
                z = minZ;
                x++;
            }
        }

        private void finishScan() {
            if (finished) {
                return;
            }
            finished = true;
            activeAutoLinkTasks.remove(player.getUniqueId(), this);
            if (capped) {
                plugin.getLogger().warning("/xrs auto 达到单次上限 " + MAX_AUTO_LINK_POINTS
                        + " 个点位，扫描已停止；请缩小半径后分批执行。");
            }
            if (scanLimited) {
                plugin.getLogger().warning("/xrs auto 达到单次扫描上限 " + MAX_AUTO_LINK_SCAN
                        + " 个方块，扫描已停止；请缩小半径后分批执行。");
            }
            final List<String> keys = new ArrayList<String>(newKeys);
            final int result = count;
            if (keys.isEmpty()) {
                if (done != null) {
                    done.accept(Integer.valueOf(0));
                }
                return;
            }
            // JDBC 删除必须在后台线程；完成后回玩家区域线程清兜底并保存。
            try {
                Scheduler.runAsync(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            storage.removePoints(keys);
                        } catch (Throwable exception) {
                            plugin.getLogger().warning("/xrs auto 清理旧冷却失败: " + exception.getMessage());
                        }
                        try {
                            Scheduler.runFor(player, new Runnable() {
                                @Override
                                public void run() {
                                    clearFallbackForPoints(new HashSet<String>(keys));
                                    if (result > 0) {
                                        save();
                                    }
                                    if (done != null) {
                                        done.accept(Integer.valueOf(result));
                                    }
                                }
                            });
                        } catch (Throwable t) {
                            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerPointLayer.java:521", t);
                            // 玩家退出，未落盘点位由 logout 取消/下次重试
                        }
                    }
                });
            } catch (Throwable failure) {
                clearFallbackForPoints(new HashSet<String>(keys));
                if (done != null) {
                    done.accept(Integer.valueOf(result));
                }
            }
        }

        void cancel(boolean rollback) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            activeAutoLinkTasks.remove(player == null ? null : player.getUniqueId(), this);
            if (rollback) {
                for (String key : newKeys) {
                    SearchPoint removed = points.get(key);
                    if (removed != null) {
                        points.remove(key, removed);
                    }
                }
                clearFallbackForPoints(new HashSet<String>(newKeys));
                newKeys.clear();
                count = 0;
            }
        }

        void finishCancelled() {
            if (finished) {
                return;
            }
            finished = true;
            if (done != null) {
                done.accept(Integer.valueOf(0));
            }
        }
    }

    /**
     * 自动扫描附近容器并绑定。
     *
     * @return 新绑定的数量
     */
    public synchronized int autoLink(Block center, int radius, String table) {
        if (center == null || center.getWorld() == null || table == null || table.trim().isEmpty()) {
            return 0;
        }
        table = SearchPoint.canonicalTable(table);
        if (table == null || table.isEmpty()) {
            return 0;
        }
        // API 调用方也可能传入超大半径；一次扫描 65³ 方块会卡住区域线程。
        radius = Math.max(1, Math.min(32, radius));
        int count = 0;
        List<String> newKeys = new ArrayList<String>();
        World world = center.getWorld();
        int minX = center.getX() - radius;
        int maxX = center.getX() + radius;
        // 1.18+ 的世界最低可以到 -64，不能写死 0，否则地下容器永远扫描不到
        int worldMinY = 0;
        try {
            Object value = world.getClass().getMethod("getMinHeight").invoke(world);
            if (value instanceof Integer) {
                worldMinY = (Integer) value;
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerPointLayer.java:591", t);
            // 1.17 及以下没有 getMinHeight，保持 0
        }
        int minY = Math.max(worldMinY, center.getY() - radius);
        int maxY = Math.min(world.getMaxHeight() - 1, center.getY() + radius);
        int minZ = center.getZ() - radius;
        int maxZ = center.getZ() + radius;
        boolean capped = false;
        boolean scanLimited = false;
        int scannedBlocks = 0;
        try {
            search:
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    // 不扫描未加载区块：既避免卡主线程，也避免自动绑定把区块加载出来
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    for (int y = minY; y <= maxY; y++) {
                        if (++scannedBlocks > MAX_AUTO_LINK_SCAN) {
                            scanLimited = true;
                            break search;
                        }
                        Block block = world.getBlockAt(x, y, z);
                        Material type = block.getType();
                        if (!settings.isAllowedBlock(type)) {
                            continue;
                        }
                        SearchPoint existing = getPoint(block);
                        if (existing != null) {
                            continue;
                        }
                        SearchPoint point = new SearchPoint(world.getName(), x, y, z, table);
                        point.setTier("");
                        points.put(point.key(), point);
                        newKeys.add(point.key());
                        count++;
                        if (count >= MAX_AUTO_LINK_POINTS) {
                            capped = true;
                            break search;
                        }
                    }
                }
            }
        } catch (Throwable exception) {
            // Folia 跨区域读取/第三方方块状态异常时，已经加入的候选点仍要清理旧冷却并落盘，
            // 不能把半批点位只留在内存里。管理员可缩小半径后重跑。
            plugin.getLogger().warning("/xrs auto 扫描中断，已保存本次已经扫描到的点位: "
                    + exception.getMessage());
        }
        if (capped) {
            plugin.getLogger().warning("/xrs auto 达到单次上限 " + MAX_AUTO_LINK_POINTS
                    + " 个点位，扫描已停止；请缩小半径后分批执行。");
        }
        if (scanLimited) {
            plugin.getLogger().warning("/xrs auto 达到单次扫描上限 " + MAX_AUTO_LINK_SCAN
                    + " 个方块，扫描已停止；请缩小半径后分批执行。");
        }
        // 新绑定的坐标可能残留上次解绑/崩溃前的冷却；一次批量删除，避免逐点查库。
        // 同时清理内存兜底：否则存储恢复正常后，readLastLoot 仍可能返回旧的兜底时间，
        // 让刚自动绑定的箱子继承一份已经不存在的冷却。
        if (!newKeys.isEmpty()) {
            // removeCooldownsQuietly 在服务器线程只入队异步删除；禁止同步 JDBC。
            removeCooldownsQuietly(newKeys, "/xrs auto 清理旧冷却");
            clearFallbackForPoints(new HashSet<String>(newKeys));
        }
        // 批量绑定只在最后写一次 points.yml
        if (count > 0) {
            save();
        }
        return count;
    }

    public void forgetVirtual(String key) {
        if (key == null || key.isEmpty()) {
            return;
        }
        boolean hadMapping = points.virtualRemove(key) != null;
        // 即使映射不存在也要清冷却：虚拟映射可能因 1 万条上限被拒绝，
        // 但冷却先写进了 Storage；方块被管理员拆掉后若不清，同一坐标的新方块会继承旧冷却。
        // 事件线程不得执行 JDBC；服务器线程自动转异步删除并保留失败日志。
        removeCooldownsQuietly(java.util.Collections.singletonList(key), "清理虚拟点位冷却");
        clearFallbackForPoint(key);
        if (hadMapping) {
            save();
        }
    }

    /** 全部搜刮点 */
    public Collection<SearchPoint> getPoints() {
        return new ArrayList<SearchPoint>(points.values());
    }

    public int size() {
        return points.size();
    }

    /**
     * 表重命名后同步所有物理点位和虚拟点位。
     * 冷却键仍按旧坐标/虚拟键保存，不需要迁移；只替换绑定的表名。
     */
    public synchronized int renameTable(String oldName, String newName) {
        int changed = 0;
        for (SearchPoint point : points.values()) {
            if (!containsTable(point, oldName)) {
                continue;
            }
            List<String> names = new ArrayList<String>(point.getTableNames().size());
            for (String name : point.getTableNames()) {
                names.add(name.equalsIgnoreCase(oldName) ? newName : name);
            }
            point.setTable(join(names));
            changed++;
        }
        boolean virtualChanged = false;
        // ConcurrentHashMap 的 entry.setValue 在不同 JDK 实现上行为不完全一致，
        // 用 replace(key, old, new) 做条件替换，避免改名过程中覆盖并发建立的新映射。
        for (Map.Entry<String, String> entry : points.virtualEntrySet()) {
            String oldSpec = entry.getValue();
            if (!specContainsTable(oldSpec, oldName)) {
                continue;
            }
            String newSpec = replaceTableInSpec(oldSpec, oldName, newName);
            if (newSpec.isEmpty()) {
                continue;
            }
            if (points.virtualReplace(entry.getKey(), oldSpec, newSpec)) {
                virtualChanged = true;
            }
        }
        if (changed > 0 || virtualChanged) {
            save();
        }
        return changed;
    }

    /** 当前虚拟点位键数量，供兼容诊断使用 */
    public int virtualKeyCount() {
        return points.virtualSize();
    }

    /** 统计某个表绑定了多少个点（含 CE/IA 虚拟点；多表点位按包含关系计数） */
    public int countByTable(String table) {
        int count = 0;
        for (SearchPoint point : points.values()) {
            if (containsTable(point, table)) {
                count++;
            }
        }
        if (table != null) {
            for (String spec : points.virtualValues()) {
                if (specContainsTable(spec, table)) {
                    count++;
                }
            }
        }
        return count;
    }

    /**
     * 异步清理失效点位/虚拟点（P0-01/P1-05）：内存变更在调用线程完成并保存；
     * 冷却删除在异步线程执行，只有全部确认成功才回主线程清兜底并回调非负计数。
     * 失败回调 -1，命令层不得发送“已清理”成功提示。
     */
    public synchronized void cleanInvalidAsync(final java.util.function.Consumer<Integer> callback) {
        int count = 0;
        final Set<String> removedKeys = new HashSet<String>();
        final Set<String> changedKeys = new HashSet<String>();
        java.util.Iterator<SearchPoint> iterator = points.values().iterator();
        while (iterator.hasNext()) {
            SearchPoint point = iterator.next();
            List<String> valid = new ArrayList<String>();
            for (String name : point.getTableNames()) {
                if (plugin.getLootManager().getTable(name) != null) {
                    valid.add(name);
                }
            }
            if (valid.isEmpty()) {
                if (points.remove(point.key(), point)) {
                    removedKeys.add(point.key());
                    count++;
                }
            } else if (valid.size() != point.getTableNames().size()) {
                String oldPrimary = point.getPrimaryTable();
                point.setTable(join(valid));
                if (oldPrimary != null && !oldPrimary.equalsIgnoreCase(point.getPrimaryTable())) {
                    point.setGlobalResetAt(0L);
                    changedKeys.add(point.key());
                }
                count++;
            }
        }
        final Set<String> virtualRemoved = new HashSet<String>();
        boolean virtualChanged = false;
        java.util.Iterator<Map.Entry<String, String>> virtualIterator = points.virtualEntrySet().iterator();
        while (virtualIterator.hasNext()) {
            Map.Entry<String, String> entry = virtualIterator.next();
            if (entry.getValue() != null && allTablesExist(entry.getValue())) {
                continue;
            }
            if (points.virtualRemove(entry.getKey(), entry.getValue())) {
                virtualRemoved.add(entry.getKey());
                virtualChanged = true;
                count++;
            }
        }
        final int total = count;
        if (count > 0 || virtualChanged) {
            save();
        }
        final java.util.List<String> deleteKeys = new ArrayList<String>();
        deleteKeys.addAll(removedKeys);
        deleteKeys.addAll(changedKeys);
        deleteKeys.addAll(virtualRemoved);
        if (deleteKeys.isEmpty()) {
            if (callback != null) {
                callback.accept(Integer.valueOf(total));
            }
            return;
        }
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    boolean ok = storage.removePointsChecked(deleteKeys).success;
                    final boolean success = ok;
                    runOnMain(new Runnable() {
                        @Override
                        public void run() {
                            if (success) {
                                clearFallbackForPoints(removedKeys);
                                clearFallbackForPoints(changedKeys);
                                clearFallbackForPoints(virtualRemoved);
                            }
                            if (callback != null) {
                                callback.accept(Integer.valueOf(success ? total : -1));
                            }
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            if (callback != null) {
                callback.accept(Integer.valueOf(-1));
            }
        }
    }

    public synchronized int cleanInvalid() {
        int count = 0;
        Set<String> removedKeys = new HashSet<String>();
        Set<String> changedKeys = new HashSet<String>();
        java.util.Iterator<SearchPoint> iterator = points.values().iterator();
        while (iterator.hasNext()) {
            SearchPoint point = iterator.next();
            java.util.List<String> valid = new java.util.ArrayList<String>();
            for (String name : point.getTableNames()) {
                if (plugin.getLootManager().getTable(name) != null) {
                    valid.add(name);
                }
            }
            if (valid.isEmpty()) {
                if (points.remove(point.key(), point)) {
                    removedKeys.add(point.key());
                    count++;
                }
            } else if (valid.size() != point.getTableNames().size()) {
                // 多表绑定只移除失效表，保留仍然存在的表，避免误删整条点位
                String oldPrimary = point.getPrimaryTable();
                point.setTable(join(valid));
                if (oldPrimary != null && !oldPrimary.equalsIgnoreCase(point.getPrimaryTable())) {
                    point.setGlobalResetAt(0L);
                    changedKeys.add(point.key());
                }
                count++;
            }
        }
        clearFallbackForPoints(removedKeys);
        clearFallbackForPoints(changedKeys);
        // 点位已经不存在或主表已变化时，旧冷却记录没有保留意义；
        // 批量清理失败只记录警告，不能阻止失效点位/映射从内存和 points.yml 中删除。
        removeCooldownsQuietly(removedKeys, "清理失效点位冷却");
        removeCooldownsQuietly(changedKeys, "清理主表变化点位冷却");
        // 虚拟表映射也要清理：表被删除后这些键永远不可能再匹配到配置，
        // 留着只会让 virtual-tables 与数据库冷却记录无限膨胀。
        boolean virtualChanged = false;
        Set<String> virtualRemoved = new HashSet<String>();
        java.util.Iterator<Map.Entry<String, String>> virtualIterator = points.virtualEntrySet().iterator();
        while (virtualIterator.hasNext()) {
            Map.Entry<String, String> entry = virtualIterator.next();
            if (entry.getValue() != null && allTablesExist(entry.getValue())) {
                continue;
            }
            // 只有确实删掉了这条旧映射，才能删除它对应的冷却；否则可能误删并发写入的新表冷却。
            if (points.virtualRemove(entry.getKey(), entry.getValue())) {
                virtualRemoved.add(entry.getKey());
                virtualChanged = true;
                count++;
            }
        }
        clearFallbackForPoints(virtualRemoved);
        removeCooldownsQuietly(virtualRemoved, "清理失效虚拟点冷却");
        if (count > 0 || virtualChanged) {
            save();
        }
        return count;
    }

    protected static String join(java.util.List<String> values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(value);
        }
        return builder.toString();
    }

    /**
     * 计算 /xrs clean 时必须保留冷却记录的键。
     * <p>
     * clean 的语义是删除“早于 30 天”的过期记录，但一次性点位（reset-time: -1）
     * 和冷却超过 30 天的点位，旧记录仍然代表有效冷却；如果直接按时间删除，
     * 这些点位会重新变成可搜刮，等于把永久限制清掉。
     * 这里按当前所有点位/虚拟点位的最大冷却时长做保守保护，宁可少清也不能误清。
     */
    public Set<String> preserveKeysForClean(long before) {
        long age = Math.max(0L, System.currentTimeMillis() - before);
        Set<String> preserve = new HashSet<String>();
        for (SearchPoint point : points.values()) {
            long reset = maxResetMillis(point.getTableNames());
            if (reset < 0L || (reset > 0L && reset >= age)) {
                preserve.add(point.key());
            }
        }
        for (Map.Entry<String, String> entry : points.virtualEntrySet()) {
            long reset = maxResetMillisForSpec(entry.getValue());
            if (reset < 0L || (reset > 0L && reset >= age)) {
                preserve.add(entry.getKey());
            }
        }
        return preserve;
    }

    /** 解析点位绑定的全部启用表，任意一张缺失则返回空列表 */
    public List<LootTable> resolveTables(String raw) {
        if (raw == null || raw.length() > SearchPoint.MAX_TABLE_SPEC_LENGTH) {
            return java.util.Collections.emptyList();
        }
        // 单表是绝大多数点位：不调用 split，避免每次开箱创建一个 String[] 和正则匹配器。
        if (raw.indexOf(',') < 0) {
            String single = raw.trim();
            if (single.isEmpty()) {
                return java.util.Collections.emptyList();
            }
            LootTable table = plugin.getLootManager().getTable(single);
            if (table == null || !table.isEnabled()) {
                return java.util.Collections.emptyList();
            }
            return java.util.Collections.singletonList(table);
        }
        List<LootTable> result = new ArrayList<LootTable>(2);
        for (String name : raw.split(",")) {
            String trimmed = name.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            LootTable table = plugin.getLootManager().getTable(trimmed);
            if (table == null || !table.isEnabled()) {
                return java.util.Collections.emptyList();
            }
            // 同一张表大小写重复绑定不应抽两次；最多允许 16 张，防止配置异常拖慢主线程。
            if (!result.contains(table)) {
                result.add(table);
            }
            if (result.size() > SearchPoint.MAX_TABLES) {
                return java.util.Collections.emptyList();
            }
        }
        return result;
    }

    /**
     * 多表绑定的总费用：每张表各自收费，避免主表免费、副表付费时被绕过。
     * 经济关闭时统一为 0，保持旧配置“关闭经济后 cost 全部失效”的语义。
     */
    protected double totalCost(List<LootTable> tables) {
        if (!settings.economyEnabled) {
            return 0.0D;
        }
        double total = 0.0D;
        for (LootTable table : tables) {
            double value = table.getCost();
            if (value > 0.0D && !Double.isNaN(value) && !Double.isInfinite(value)) {
                total += value;
                if (total >= RollResult.MAX_MONEY) {
                    return RollResult.MAX_MONEY;
                }
            }
        }
        return total;
    }


}
