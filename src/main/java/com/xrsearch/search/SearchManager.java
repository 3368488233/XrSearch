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
public class SearchManager {

    private final XrSearch plugin;
    private final Storage storage;
    /** /xrs reload 会整体替换 Settings 快照；volatile 保证区域线程看到新引用 */
    private volatile SettingsSnapshot settings;
    private final File file;
    // 状态容器独立成类：点位/虚拟表、兜底冷却、会话表、点位锁各自有清晰边界，
    // SearchManager 只保留门面与业务编排。容器本身仍是并发的（Folia 区域线程）。
    private final PointRepository points = new PointRepository();
    private final FallbackCooldownStore fallback = new FallbackCooldownStore();
    private final SessionRegistry sessions = new SessionRegistry();
    private final PointLockRegistry pointLocks = new PointLockRegistry();
    private final SearchPersistence persistence;
    /**
     * 点位锁与“会话入表/离表”必须作为一个整体更新。
     * 旧实现先 remove(session) 再 remove(pointLock)，两者之间的窗口里同一玩家重新开箱，
     * 旧会话的收尾可能把新会话刚拿到的锁删掉；Folia 多区域线程下这会变成偶发双开会话。
     */
    private final Object pointLockMonitor = new Object();
    /** 全局冷却（含虚拟点）使用的固定 UUID */
    public static final UUID GLOBAL_UUID = new UUID(0L, 0L);
    /**
     * CE/IA 自动绑定会为每个方块生成虚拟键；没有上限时长期运行会把
     * points.yml 写爆、内存也被历史方块占满。达到上限后只停止新增映射，
     * 实际冷却仍按存储键生效（不会放行重复搜刮），只是 /xrs reset 无法枚举这些孤儿键。
     */
    private static final int MAX_VIRTUAL_TABLES = 20000;
    /** 单次 /xrs auto 的硬上限：避免超平坦/容器密集地图一次写入数万点位并卡住区域线程。 */
    private static final int MAX_AUTO_LINK_POINTS = 4096;
    /**
     * 单次自动绑定的方块检查上限。半径 32 时理论范围约 27.4 万格，
     * 空地图全扫一遍会长时间占用区域线程；达到上限就停止，提示管理员缩小半径。
     */
    private static final int MAX_AUTO_LINK_SCAN = 65536;
    private volatile boolean virtualLimitWarned = false;
    /** /xrs reload 期间拒绝新会话，避免区域线程读到替换中的点位/表对象 */
    private volatile boolean reloading = false;
    /**
     * 重载闸门：startSearch 持读锁，beginReload 短暂拿写锁排空读者。
     * 真正的配置替换发生在 reloading=true 且没有读者的阶段，因此不会被旧会话
     * 持有的旧表对象干扰；写锁不会跨越 endAllSessions 的跨线程等待。
     */
    private final java.util.concurrent.locks.ReentrantReadWriteLock reloadGate =
            new java.util.concurrent.locks.ReentrantReadWriteLock();

    /** 双箱子水平相邻方向；常量数组避免每次右键都新建临时二维数组。 */
    private static final int[][] CHEST_NEIGHBOR_OFFSETS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };

    public SearchManager(XrSearch plugin, Storage storage) {
        this.plugin = plugin;
        this.storage = storage;
        this.settings = plugin.getSettings();
        this.file = new File(plugin.getDataFolder(), "points.yml");
        this.persistence = new SearchPersistence(plugin.getLogger(), file, points, fallback);
    }

    /** /xrs reload 切换到新的配置快照；旧会话仍持有它们自己的 Settings */
    public void setSettings(SettingsSnapshot settings) {
        if (settings != null) {
            this.settings = settings;
        }
    }

    /**
     * 标记正在重载；期间新的搜刮请求直接返回，避免读到半新半旧的配置。
     * <p>
     * 这里采用“两阶段”而不是一直持有写锁：先置 reloading，再短暂拿写锁把
     * 已经在临界区里的 startSearch 排空，随后立即释放。若一直持写锁去等待
     * Folia 区域线程取消会话，而该区域线程正好阻塞在 readLock 上，就会互相等待。
     * 释放写锁后 reloading 仍为 true，新请求会在拿读锁前就被拒绝，不会读配置。
     */
    public void beginReload() {
        reloading = true;
        reloadGate.writeLock().lock();
        reloadGate.writeLock().unlock();
    }

    public void endReload() {
        reloading = false;
    }

    /**
     * 删除战利品表前取得独占闸门。
     * <p>
     * 写锁会等待所有正在创建中的搜刮会话完成 open()，随后再检查活动会话；
     * 只要返回 true，命令线程在 endTableDelete() 之前都持有写锁，新玩家无法在这段时间
     * 用已删除的表创建会话。这样“检查没人在搜 → 另一个玩家刚好开箱 → 删表”的窗口被彻底关闭。
     * <p>
     * 必须在同一线程配对调用 {@link #endTableDelete()}，建议放在 finally。
     */
    public boolean beginTableDelete(String tableName) {
        if (tableName == null || tableName.trim().isEmpty()) {
            return false;
        }
        reloadGate.writeLock().lock();
        // 成功时故意把写锁交给调用方，由 endTableDelete() 释放；
        // 失败/异常时必须在 finally 里释放，否则一次拒绝就会永久锁住重载与删表。
        boolean handedOver = false;
        try {
            if (reloading || hasActiveSessionForTable(tableName)) {
                return false;
            }
            handedOver = true;
            return true;
        } finally {
            if (!handedOver) {
                reloadGate.writeLock().unlock();
            }
        }
    }

    /** 结束删表独占闸门；未持有写锁时安全返回。 */
    public void endTableDelete() {
        if (reloadGate.writeLock().isHeldByCurrentThread()) {
            reloadGate.writeLock().unlock();
        }
    }

    /** 加载 points.yml；真正的文件解析与快照替换由 SearchPersistence 负责。 */
    public void load() {
        persistence.load();
    }

    /** 标记 points.yml 需要保存；持久化层负责合并同一秒内的多次写入。 */
    public void save() {
        persistence.save();
    }

    /** 重载前落盘尚未保存的改动。 */
    public void flushIfDirty() {
        persistence.flushIfDirty();
    }

    /** 管理命令/关服用：立即同步写盘。 */
    public void saveNow() {
        persistence.saveNow();
    }

    /** 关服时等待异步写盘完成；超时返回 false，由调用方记录。 */
    public boolean awaitPendingWrites(long timeoutMillis) {
        return persistence.awaitPending(timeoutMillis);
    }

    /**
     * 批量删除点位冷却。管理命令/解绑不应因为存储短暂故障而直接抛异常：
     * 点位映射仍按内存结果继续处理，旧冷却最多让该点暂时不可搜，
     * 管理员可用 /xrs reset 再清一次，不能把已经完成的绑定/解绑卡死。
     */
    private int removeCooldownsQuietly(Collection<String> keys, String action) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        try {
            return storage.removePoints(keys);
        } catch (Throwable exception) {
            plugin.getLogger().warning(action + "失败（已继续处理点位）: " + exception.getMessage());
            return 0;
        }
    }

    /** 批量删除某个玩家的冷却；异常处理语义与 {@link #removeCooldownsQuietly(Collection, String)} 一致。 */
    private int removePlayerCooldownsQuietly(UUID uuid, Collection<String> keys, String action) {
        if (uuid == null || keys == null || keys.isEmpty()) {
            return 0;
        }
        try {
            return storage.remove(uuid, keys);
        } catch (Throwable exception) {
            plugin.getLogger().warning(action + "失败（已继续处理点位）: " + exception.getMessage());
            return 0;
        }
    }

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
                } catch (Throwable ignored) {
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
            saveNow();
            return previous;
        }

        SearchPoint point = new SearchPoint(block.getWorld().getName(), block.getX(), block.getY(), block.getZ(), table);
        point.setTier(tier);
        // 没有内存点位时，底层可能还留着上次解绑/崩溃前的冷却记录；重新绑定必须从干净状态开始。
        removeCooldownsQuietly(java.util.Collections.singleton(point.key()), "清理重新绑定前旧冷却");
        clearFallbackForPoint(point.key());
        points.put(point.key(), point);
        saveNow();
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

    private boolean unlinkPointInternal(SearchPoint point, boolean requireInactive) {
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
        saveNow();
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
            saveNow();
        }
        return count;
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
        } catch (Throwable ignored) {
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
            try {
                storage.removePoints(newKeys);
            } catch (Throwable exception) {
                // 冷却清理失败不能阻断点位落盘；旧冷却最多让这批点暂时不可搜，
                // 管理员可用 /xrs reset 清理，不能把整批新绑定丢掉。
                plugin.getLogger().warning("/xrs auto 清理旧冷却失败: " + exception.getMessage());
            } finally {
                // 无论存储删除是否抛异常，内存兜底都必须清掉；否则存储恢复后
                // readLastLoot() 仍可能取到已经不存在的旧冷却，让新绑定点继续不可搜。
                clearFallbackForPoints(new HashSet<String>(newKeys));
            }
        }
        // 批量绑定只在最后写一次 points.yml
        if (count > 0) {
            saveNow();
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
        try {
            storage.removePoints(java.util.Collections.singletonList(key));
        } catch (Throwable exception) {
            // 拆方块后的清理是尽力而为：存储异常不能把延迟任务打断，也不能让
            // 已经失效的 virtual-tables 映射继续留在内存里。
            plugin.getLogger().warning("清理虚拟点位冷却失败: " + exception.getMessage());
        }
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

    // ============================================================
    //  冷却
    // ============================================================

    /** 写冷却；失败时保留内存兜底，供 remaining() 失败关闭 */
    private boolean storeLastLoot(UUID uuid, String pointKey, long time) {
        boolean ok;
        try {
            ok = storage.setLastLoot(uuid, pointKey, time);
        } catch (Throwable exception) {
            // Storage 是插件可替换边界；自定义实现抛异常时不能把整个开箱/收尾流程带崩，
            // 按写入失败处理并保留内存兜底，后续读取仍能失败关闭。
            ok = false;
            if (settings.debug) {
                settings.debug("冷却写入异常: 玩家=" + uuid + " key=" + pointKey
                        + " 原因=" + exception.getMessage());
            }
        }
        if (settings.debug) {
            settings.debug("冷却写入: 玩家=" + uuid + " key=" + pointKey + " 时间=" + time + " 成功=" + ok);
        }
        if (ok) {
            fallbackRemove(uuid, pointKey);
        } else if (!fallbackPut(uuid, pointKey, time) && fallback.markLimitWarned()) {
            plugin.getLogger().warning("存储写入持续失败，冷却兜底已超过 " + FallbackCooldownStore.MAX_ENTRIES
                    + " 条；后续记录不再进入内存兜底（读取失败仍会按冷却处理）。");
        }
        return ok;
    }

    /** 读冷却；数据库读取异常时，如果有内存兜底就用兜底，否则交给调用方失败关闭 */
    private long readLastLoot(UUID uuid, String pointKey) {
        Long fallback = fallbackGet(uuid, pointKey);
        long value;
        try {
            value = storage.getLastLoot(uuid, pointKey);
        } catch (Throwable exception) {
            value = Storage.ERROR;
            if (settings.debug) {
                settings.debug("冷却读取异常: 玩家=" + uuid + " key=" + pointKey
                        + " 原因=" + exception.getMessage());
            }
        }
        if (value == Storage.ERROR) {
            return fallback == null ? Storage.ERROR : fallback;
        }
        if (fallback != null && fallback > value) {
            return fallback;
        }
        return value;
    }

    /** 取某个玩家/点位的兜底时间；没有时返回 null。 */
    private Long fallbackGet(UUID uuid, String pointKey) {
        return fallback.get(uuid, pointKey);
    }

    /** 写入兜底时间；达到上限且没有旧记录时返回 false。 */
    private boolean fallbackPut(UUID uuid, String pointKey, long time) {
        return fallback.put(uuid, pointKey, time);
    }

    /** 清除某个玩家/点位的内存兜底。 */
    private void clearFallback(UUID uuid, String pointKey) {
        fallback.remove(uuid, pointKey);
    }

    /** 移除一个玩家/点位的兜底；没有记录时不改变计数。 */
    private void fallbackRemove(UUID uuid, String pointKey) {
        fallback.remove(uuid, pointKey);
    }

    /** 点位被删除时清除它的所有内存兜底。 */
    private void clearFallbackForPoint(String pointKey) {
        fallback.removePoint(pointKey);
    }

    /** 批量清除多个点位的兜底。 */
    private void clearFallbackForPoints(Set<String> pointKeys) {
        fallback.removePoints(pointKeys);
    }

    /** 删除一个点位的全部分组。 */
    private void fallbackRemovePoint(String pointKey) {
        fallback.removePoint(pointKey);
    }

    /** 清空全部兜底。 */
    private void fallbackClear() {
        fallback.clear();
    }

    /** 冷却时间加法：任何溢出都按“永久”处理，绝不能让 long 回绕成负数绕过冷却。 */
    private static long addClamped(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        return base > Long.MAX_VALUE - delta ? Long.MAX_VALUE : base + delta;
    }

    /** 整点向上取整；乘法溢出时回退到永久。 */
    private static long roundUpClamped(long value, long unit) {
        if (unit <= 0L) {
            return value;
        }
        long cycles = value / unit;
        if (cycles >= Long.MAX_VALUE / unit) {
            return Long.MAX_VALUE;
        }
        return (cycles + 1L) * unit;
    }

    /** 剩余冷却毫秒，0 表示可以搜刮 */
    public long remaining(SearchPoint point, Player player) {
        if (point == null) {
            return 0L;
        }
        if (point.isPreview()) {
            return 0L;
        }
        LootTable table = plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null) {
            // 点位仍指向已删除的表时不能把“无表”当成“无冷却”放行；
            // 正常开箱入口会先拒绝该点位，这里再失败关闭，保护 API / 命令调用方。
            return Long.MAX_VALUE;
        }
        if (table.getResetMillis() == 0) {
            return 0L;
        }
        // 个人冷却必须有玩家上下文；没有玩家时失败关闭，绝不能当作“无冷却”放行。
        if (player == null && !table.isGlobal()) {
            return Long.MAX_VALUE;
        }
        // reset-time: -1 表示一次性搜刮点：搜过之后永久不可再搜
        if (table.getResetMillis() < 0) {
            long last;
            if (point.isVirtual()) {
                last = readLastLoot(table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key());
            } else if (table.isGlobal()) {
                // 物理全服一次性点仍以 points.yml 的哨兵为主；同时兼容重载窗口里
                // 旧会话写入存储的全局哨兵，避免重载后旧点对象被替换而丢失永久冷却。
                last = point.getGlobalResetAt() > 0 ? 1L
                        : readLastLoot(GLOBAL_UUID, point.key());
            } else {
                last = readLastLoot(player.getUniqueId(), point.key());
            }
            if (last == Storage.ERROR) {
                return Long.MAX_VALUE;
            }
            return last > 0 ? Long.MAX_VALUE : 0L;
        }
        long now = System.currentTimeMillis();
        // 现实方块的全服冷却在 points.yml 里存的是“下次可搜刮时间”，
        // 不能再当成上次搜刮时间叠加一次 reset，否则会变成双倍冷却。
        if (!point.isVirtual() && table.isGlobal()) {
            long deadline = point.getGlobalResetAt();
            if (deadline > now) {
                return deadline - now;
            }
            // 旧会话可能在 reload 后（新 points.yml 已加载）才落冷却；
            // 物理全服点额外查一次存储，避免这段窗口丢失冷却导致重复搜刮。
            long last = readLastLoot(GLOBAL_UUID, point.key());
            if (last == Storage.ERROR) {
                return Long.MAX_VALUE;
            }
            if (last <= 0L) {
                return 0L;
            }
            long reset = table.getResetMillis();
            long storedDeadline = table.isRoundDown() && reset > 0
                    ? roundUpClamped(last, reset) : addClamped(last, reset);
            return Math.max(0L, storedDeadline - now);
        }
        long last = readLastLoot(
                table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key());
        if (settings.debug) {
            settings.debug("冷却读取: 玩家=" + (table.isGlobal() ? "GLOBAL" : player.getName())
                    + " key=" + point.key() + " last=" + last + " reset=" + table.getResetMillis()
                    + " now=" + now);
        }
        if (last == Storage.ERROR) {
            // 数据库读取失败时失败关闭：宁可显示“永久”也不能让全服在故障期间无限刷取。
            return Long.MAX_VALUE;
        }
        if (last <= 0) {
            return 0L;
        }
        long reset = table.getResetMillis();
        long deadline = addClamped(last, reset);
        // round-down：把上次搜刮时间向下取整到冷却单位，实现“整点刷新”
        if (table.isRoundDown() && reset > 0) {
            deadline = roundUpClamped(last, reset);
        }
        return Math.max(0L, deadline - now);
    }

    /** 是否仍在冷却中 */
    public boolean isOnCooldown(SearchPoint point, Player player) {
        if (point == null || player == null) {
            return true;
        }
        if (player.hasPermission("xrsearch.bypass")) {
            return false;
        }
        return remaining(point, player) > 0;
    }

    /** 记录已搜刮 */
    public void markLooted(SearchPoint point, Player player) {
        markLooted(point, player, null);
    }

    /**
     * 记录已搜刮，并使用会话开始时持有的表计算冷却。
     * <p>
     * 会话进行期间管理员可能重载/改绑点位；如果这里重新按 point 当前绑定取表，
     * 就会用新表的 reset-time 结算旧会话，轻则冷却时长错误，重则把一次性点写成可重复搜刮。
     * 外部 API 仍可调用上面的两参数版本，按当前绑定解析。
     */
    public void markLooted(SearchPoint point, Player player, LootTable sessionTable) {
        if (point == null || point.isPreview()) {
            return;
        }
        LootTable table = sessionTable != null
                ? sessionTable : plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null || table.getResetMillis() == 0) {
            return;
        }
        if (player == null && !table.isGlobal()) {
            // 个人冷却没有玩家 UUID 时不能写入；全局点仍可继续记 GLOBAL_UUID。
            return;
        }
        long now = System.currentTimeMillis();
        if (point.isVirtual()) {
            storeLastLoot(table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key(), now);
            // 虚拟点不在 points.yml 里；只有映射新增/变化时才需要写点位文件。
            // 每次虚拟点都全量写 1 万点会制造无意义的磁盘 IO。
            // 映射必须保存完整多表 spec，不能只写主表：CE/IA 自动绑定支持逗号多表，
            // 只写主表会让重启后的虚拟点丢失副表奖励。
            String spec = SearchPoint.canonicalTable(point.getTable());
            if (spec.isEmpty()) {
                spec = table.getName();
            }
            String previous = points.virtualGet(point.key());
            if (previous != null
                    && SearchPoint.canonicalTable(previous).equalsIgnoreCase(spec)) {
                // 映射已存在：冷却已经写入 Storage，不需要为了同一张表全量写 points.yml。
                return;
            }
            if (previous == null && points.virtualSize() >= MAX_VIRTUAL_TABLES) {
                if (!virtualLimitWarned) {
                    virtualLimitWarned = true;
                    plugin.getLogger().warning("虚拟点映射超过 " + MAX_VIRTUAL_TABLES
                            + " 条，新 CE/IA 方块不再写入 points.yml（冷却仍生效）。");
                }
                return;
            }
            points.virtualPut(point.key(), spec);
            save();
            return;
        }
        if (table.getResetMillis() < 0) {
            // 一次性搜刮点：写入哨兵值，之后 remaining 返回“永久”
            if (table.isGlobal()) {
                point.setGlobalResetAt(Long.MAX_VALUE);
                storeLastLoot(GLOBAL_UUID, point.key(), now);
                save();
            } else {
                storeLastLoot(player.getUniqueId(), point.key(), now);
            }
            return;
        }
        if (settings.debug) {
            settings.debug("记录冷却: key=" + point.key() + " 表=" + table.getName());
        }
        long reset = table.getResetMillis();
        long next = addClamped(now, reset);
        if (table.isRoundDown() && reset > 0) {
            // 全局点存的是“下次可搜时间”，必须在这里就按整点取整；
            // 否则 remaining() 对全局点直接返回 deadline，round-down 会失效。
            next = roundUpClamped(now, reset);
        }
        if (table.isGlobal()) {
            point.setGlobalResetAt(next);
            // 除 points.yml 的“下次可搜时间”外，再落一条全服记录；
            // 主要覆盖 Folia 重载时旧会话在新点位加载后才结束的窗口。
            storeLastLoot(GLOBAL_UUID, point.key(), now);
            save();
        } else {
            storeLastLoot(player.getUniqueId(), point.key(), now);
        }
    }

    /** 清除某个玩家的冷却 */
    public synchronized int resetPlayer(Player player, String tableName) {
        if (player == null) {
            return 0;
        }
        int count = 0;
        boolean all = tableName == null || tableName.equalsIgnoreCase("all");
        boolean pointsChanged = false;
        List<String> personalKeys = new ArrayList<String>();
        List<String> virtualGlobalKeys = new ArrayList<String>();
        List<String> physicalGlobalKeys = new ArrayList<String>();
        for (SearchPoint point : points.values()) {
            // 冷却只由主表决定。点位同时绑定 A、B 时，重置副表 B 不能清掉
            // 主表 A 的个人/全局冷却，否则玩家可以借重置副表提前搜刮 A。
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            personalKeys.add(point.key());
            clearFallback(player.getUniqueId(), point.key());
            clearFallback(GLOBAL_UUID, point.key());
            if (point.getGlobalResetAt() != 0L) {
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
            LootTable pointTable = plugin.getLootManager().getTable(point.getPrimaryTable());
            // 只有全服点才存在 GLOBAL_UUID 记录；个人点的记录在玩家名下，
            // 绝不能调用 removePoints 把其他玩家的个人冷却一起清掉。
            if (pointTable != null && pointTable.isGlobal()) {
                physicalGlobalKeys.add(point.key());
            }
        }
        for (Map.Entry<String, String> entry : new ArrayList<Map.Entry<String, String>>(points.virtualEntrySet())) {
            if (!all && !isPrimarySpec(entry.getValue(), tableName)) {
                continue;
            }
            personalKeys.add(entry.getKey());
            LootTable virtualTable = plugin.getLootManager().getTable(primaryTableOfSpec(entry.getValue()));
            // 个人虚拟点（CE/IA 自动绑定）只清当前玩家，绝不能 removePoints 清掉全服所有玩家。
            if (virtualTable != null && virtualTable.isGlobal()) {
                virtualGlobalKeys.add(entry.getKey());
            }
            clearFallback(player.getUniqueId(), entry.getKey());
            clearFallback(GLOBAL_UUID, entry.getKey());
        }
        // 10,000 个点逐个 DELETE 会让 /xrs reset 卡住主线程；改为一次批量删除。
        if (!personalKeys.isEmpty()) {
            count += removePlayerCooldownsQuietly(player.getUniqueId(), personalKeys, "清除玩家个人冷却");
        }
        // 虚拟点/物理全服点的全局记录都存在 GLOBAL_UUID。
        java.util.List<String> globalKeys = new ArrayList<String>(virtualGlobalKeys);
        globalKeys.addAll(physicalGlobalKeys);
        if (!globalKeys.isEmpty()) {
            count += removeCooldownsQuietly(globalKeys, "清除全服点位冷却");
        }
        // 没有点位内存变化时不需要重写 points.yml；存储删除已经独立完成。
        if (pointsChanged) {
            saveNow();
        }
        return count;
    }

    /** 清除某个表所有玩家（含离线）的冷却 */
    public synchronized int resetTable(String tableName) {
        boolean all = tableName != null && tableName.equalsIgnoreCase("all");
        boolean pointsChanged = false;
        Set<String> keys = new HashSet<String>();
        for (SearchPoint point : points.values()) {
            // 与 resetPlayer 同理：副表没有独立冷却，不能清掉主表的记录。
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            keys.add(point.key());
            if (point.getGlobalResetAt() != 0L) {
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
        }
        for (Map.Entry<String, String> entry : points.virtualEntrySet()) {
            if (all || isPrimarySpec(entry.getValue(), tableName)) {
                keys.add(entry.getKey());
                // 只清冷却，不解除 CE/IA 自动绑定的虚拟键；解绑只在删表或 /xrs unlink 时发生。
            }
        }
        int count = removeCooldownsQuietly(keys, "按表清除全服冷却");
        // 内存兜底也必须一并清除，否则数据库写入失败过的点会在 reset 后继续冷却。
        // 兜底已按 pointKey 分组：全表重置直接清空；指定表只删本次匹配到的点位分组，
        // 不再遍历全部兜底记录，也不会误删其他表/其他玩家的个人冷却。
        if (all) {
            fallbackClear();
        } else {
            for (String key : keys) {
                fallbackRemovePoint(key);
            }
        }
        if (pointsChanged) {
            saveNow();
        }
        return count;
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
            saveNow();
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

    /** 表名是否存在（用于清理失效绑定） */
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
            saveNow();
        }
        return count;
    }

    private static String join(java.util.List<String> values) {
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

    private long maxResetMillis(Collection<String> tableNames) {
        long max = 0L;
        if (tableNames == null) {
            return max;
        }
        for (String name : tableNames) {
            LootTable table = plugin.getLootManager().getTable(name);
            if (table == null) {
                continue;
            }
            long reset = table.getResetMillis();
            if (reset < 0L) {
                return -1L;
            }
            if (reset > max) {
                max = reset;
            }
        }
        return max;
    }

    /** 多表 spec 的主表（第一张表）；规范化为空时返回 null。 */
    private static String primaryTableOfSpec(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return null;
        }
        int comma = canonical.indexOf(',');
        return comma < 0 ? canonical : canonical.substring(0, comma);
    }

    /** 多表 spec 是否包含指定表（大小写不敏感）。 */
    private static boolean specContainsTable(String spec, String table) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty() || table == null) {
            return false;
        }
        for (String name : canonical.split(",")) {
            if (name.equalsIgnoreCase(table)) {
                return true;
            }
        }
        return false;
    }

    /** 冷却/重置只认主表；副表不能单独清掉主表的冷却。 */
    private static boolean isPrimarySpec(String spec, String tableName) {
        String primary = primaryTableOfSpec(spec);
        return primary != null && tableName != null && primary.equalsIgnoreCase(tableName);
    }

    /** 把 spec 里所有旧表名替换为新表名，返回规范化后的新 spec。 */
    private static String replaceTableInSpec(String spec, String oldName, String newName) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(canonical.length() + 16);
        for (String part : canonical.split(",")) {
            String name = part.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(name.equalsIgnoreCase(oldName) ? newName : name);
        }
        return SearchPoint.canonicalTable(builder.toString());
    }

    /** 从 spec 中移除指定表，返回规范化后的剩余 spec；没有剩余时为空串。 */
    private static String removeTableFromSpec(String spec, String table) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty() || table == null) {
            return canonical;
        }
        StringBuilder builder = new StringBuilder(canonical.length());
        for (String part : canonical.split(",")) {
            String name = part.trim();
            if (name.isEmpty() || name.equalsIgnoreCase(table)) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(name);
        }
        return SearchPoint.canonicalTable(builder.toString());
    }

    /** 虚拟点 spec 的所有表都存在才可用；任意一张缺失都清理整条映射。 */
    private boolean allTablesExist(String spec) {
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

    /** 多表 spec 的最大冷却；任意一张一次性表都按永久保护。 */
    private long maxResetMillisForSpec(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return 0L;
        }
        return maxResetMillis(java.util.Arrays.asList(canonical.split(",")));
    }

    // ============================================================
    //  搜刮会话
    // ============================================================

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
    private double totalCost(List<LootTable> tables) {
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

    /** 点位是否绑定了某张表（支持多表） */
    public boolean containsTable(SearchPoint point, String tableName) {
        if (point == null || tableName == null) {
            return false;
        }
        for (String name : point.getTableNames()) {
            if (name.equalsIgnoreCase(tableName)) {
                return true;
            }
        }
        return false;
    }

    /** 某张表是否是该点位的主表（冷却与重置以主表为准；权限/条件/费用逐表校验） */
    private boolean isPrimaryTable(SearchPoint point, String tableName) {
        return point != null && tableName != null
                && point.getPrimaryTable() != null
                && point.getPrimaryTable().equalsIgnoreCase(tableName);
    }

    /**
     * 以预览方式打开一张表的搜刮界面（/xrs touch）。
     * <p>
     * 预览不写冷却、不扣费、不检查空手与领地，仅用于管理员验收界面和品质节奏。
     *
     * @param key      预览会话键，例如 ani:<uuid>:<random>
     * @param location 粒子与距离判断的位置
     */
    public boolean startPreviewSearch(Player player, String key, String tableName, Location location) {
        if (player == null) {
            return false;
        }
        LootTable table = plugin.getLootManager().getTable(tableName);
        if (table == null || !table.isEnabled()) {
            plugin.getMessages().send(player, "command.not-found", "table", tableName);
            return false;
        }
        Location target = location == null ? player.getLocation() : location;
        SearchPoint point = SearchPoint.virtual(key, target, table.getName(), true);
        // 预览跳过“必须空手”检查，管理员可以手持任意物品查看界面。
        boolean started = startSearch(player, point, true);
        // 预览不写 virtual-tables；CE/IA 的虚拟键由 markLooted() 在记录冷却时落盘。
        return started;
    }

    /**
     * 玩家右键搜刮点，开始一次搜索。
     */
    public boolean startSearch(Player player, SearchPoint point) {
        return startSearch(player, point, false);
    }

    /**
     * 开始一次搜索。
     *
     * @param ignoreEmptyHand 预览来源为 true，避免“必须空手”拦住管理员预览
     */
    public boolean startSearch(Player player, SearchPoint point, boolean ignoreEmptyHand) {
        if (player == null || point == null) {
            return false;
        }
        // 重载期间直接拒绝；这个快速检查发生在拿读锁之前，避免 Folia 区域线程
        // 阻塞在写锁/读锁上，而重载线程又等该区域线程执行取消任务。
        if (reloading) {
            plugin.getMessages().send(player, "search.failed");
            return false;
        }
        // 读锁覆盖“重载检查 + 创建会话 + 打开界面”的完整区间。
        // 只检查一个 volatile 布尔值会在检查与 open() 之间留下重载窗口。
        reloadGate.readLock().lock();
        try {
            if (reloading) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
            // 同一玩家的并发入口（右键 + 命令预览 + 自动绑定）只能有一个真正进入创建流程。
            UUID playerId = player.getUniqueId();
            if (!sessions.markStarting(playerId)) {
                plugin.getMessages().send(player, "search.already-open");
                return false;
            }
            try {
                return startSearchInternal(player, point, ignoreEmptyHand, playerId);
            } catch (Throwable exception) {
                // 外部事件、物品构建或第三方 API 的意外异常不能把玩家永久卡在“正在搜刮”。
                plugin.getLogger().log(Level.WARNING, "创建搜刮会话失败: " + exception.getMessage(), exception);
                // 不持有会话时，抢到的点位锁必须释放；否则该容器会永久锁给这个 UUID。
                if (!sessions.containsKey(playerId)) {
                    releasePointLock(point.key(), playerId);
                }
                try {
                    plugin.getMessages().send(player, "search.failed");
                } catch (Throwable ignored) {
                    // 玩家刚好下线
                }
                return false;
            } finally {
                sessions.clearStarting(playerId);
            }
        } finally {
            reloadGate.readLock().unlock();
        }
    }

    /**
     * 原子地取点位锁。检查会话表、清理同 UUID 的陈旧锁、写入新锁必须在同一监视器内完成；
     * 否则 removeSession 的点位锁清理会与新会话取锁交错。
     *
     * @return false 表示同一点位已被其他玩家占用，或该玩家已经有会话
     */
    private boolean acquirePointLock(String pointKey, UUID playerId) {
        if (pointKey == null || playerId == null) {
            return false;
        }
        return pointLocks.acquire(pointKey, playerId, pointLockMonitor, sessions);
    }

    /** 释放点位锁；与 acquirePointLock/removeSession 共用同一把监视器。 */
    private void releasePointLock(String pointKey, UUID playerId) {
        if (pointKey == null || playerId == null) {
            return;
        }
        pointLocks.release(pointKey, playerId, pointLockMonitor);
    }

    private boolean startSearchInternal(Player player, SearchPoint point, boolean ignoreEmptyHand,
                                        UUID playerId) {
        // 重载会在事件取点与下一 tick 真正开始之间替换点位对象；
        // 物理点必须用当前 map 里的对象，否则旧对象上的全服冷却无法写回 points.yml。
        if (!point.isVirtual()) {
            SearchPoint currentPoint = points.get(point.key());
            if (currentPoint == null) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
            point = currentPoint;
        }
        List<LootTable> tables = resolveTables(point.getTable());
        if (tables.isEmpty()) {
            plugin.getMessages().send(player, "command.not-found", "table", point.getTable());
            return false;
        }
        LootTable table = tables.get(0);
        // resolveTables 已经逐张检查过；这里在真正抽奖前再检查一次，
        // 覆盖“解析完成后管理员在 GUI/网页把副表禁用”的并发窗口。
        for (LootTable candidate : tables) {
            if (!candidate.isEnabled()) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
        }
        if (!player.hasPermission("xrsearch.use")) {
            plugin.getMessages().send(player, "general.no-permission");
            return false;
        }
        if (sessions.containsKey(playerId)) {
            plugin.getMessages().send(player, "search.already-open");
            return false;
        }
        if (!point.isEnabled()) {
            plugin.getMessages().send(player, "search.failed");
            return false;
        }
        // 多表点位会同时抽取所有表，因此每一张表的权限与条件都必须满足；
        // 只检查第一张表会让无权限玩家拿到副表奖励。
        for (LootTable candidate : tables) {
            String candidatePermission = candidate.getPermission();
            if (candidatePermission != null && !candidatePermission.isEmpty()
                    && !player.hasPermission(candidatePermission)) {
                plugin.getMessages().send(player, "search.need-permission");
                Compat.playSound(player, settings.sound("denied"), 1.0F, 1.0F);
                return false;
            }
            String failedCondition = ConditionChecker.firstFailure(candidate.getConditions(), player);
            if (failedCondition != null) {
                plugin.getMessages().send(player, "search.need-permission");
                if (settings.debug) {
                    settings.debug("条件未满足: " + failedCondition + " 表: " + candidate.getName()
                            + " 玩家: " + player.getName());
                }
                Compat.playSound(player, settings.sound("denied"), 1.0F, 1.0F);
                return false;
            }
        }
        if (!ignoreEmptyHand && settings.requireEmptyHand
                && !ItemUtil.isAir(Compat.getItemInMainHand(player))) {
            plugin.getMessages().send(player, "search.need-empty-hand");
            return false;
        }
        if (settings.sneakToLoot && !player.isSneaking()) {
            plugin.getMessages().send(player, "search.need-sneak");
            return false;
        }
        // 对外 API 事件：允许其它插件取消本次搜刮
        com.xrsearch.api.event.XrSearchEvent searchEvent =
                new com.xrsearch.api.event.XrSearchEvent(player, point, table);
        try {
            Bukkit.getPluginManager().callEvent(searchEvent);
        } catch (Throwable exception) {
            // 外部监听器异常不能把整个搜刮线程打断；记录后按“未取消”继续。
            plugin.getLogger().log(Level.WARNING, "XrSearchEvent 监听器异常: " + exception.getMessage(), exception);
        }
        if (searchEvent.isCancelled()) {
            return false;
        }

        // 预览（/xrs test、/xrs aniget、/xrs anigive）只验证界面与品质节奏，
        // 不扣费、不写冷却；有 cost 的表在预览时也不能悄悄扣钱。
        double cost = point.isPreview() ? 0.0D : totalCost(tables);
        if (cost > 0) {
            if (!VaultHook.isEnabled()) {
                plugin.getMessages().send(player, "general.no-economy");
                return false;
            }
            if (!VaultHook.has(player, cost)) {
                plugin.getMessages().send(player, "search.not-enough-money",
                        "cost", String.valueOf(cost),
                        "balance", String.valueOf(VaultHook.getBalance(player)));
                return false;
            }
        }

        // 先占点位锁，再抽奖：否则两个玩家同时打开同一个箱子会各自触发
        // XrSearchEvent/XrLootEvent 并各自抽一次奖，失败者随后才收到 busy，
        // 外部监听器与随机数已经被无意义地消费。
        if (!acquirePointLock(point.key(), playerId)) {
            if (sessions.containsKey(playerId)) {
                plugin.getMessages().send(player, "search.already-open");
            } else {
                plugin.getMessages().send(player, "search.busy");
            }
            Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
            return false;
        }
        // 拿到点位锁后再检查冷却：这是本流程唯一的冷却查询，既避免 H2/MySQL
        // 每次开箱读两遍数据库，也能覆盖并发玩家刚完成搜刮的窗口。
        long lockedCooldown = remaining(point, player);
        if (lockedCooldown > 0 && !player.hasPermission("xrsearch.bypass")) {
            releasePointLock(point.key(), playerId);
            String path = table.isGlobal() ? "search.cooldown-global" : "search.cooldown";
            plugin.getMessages().send(player, path,
                    "time", com.xrsearch.util.Text.formatTime(lockedCooldown));
            Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
            return false;
        }

        // 抽取战利品（支持同一容器绑定多张表，逐表汇总）
        RollResult result = new RollResult();
        for (LootTable lootTable : tables) {
            result.merge(plugin.getLootManager().getRoller().roll(lootTable, player, plugin.getLootManager()));
        }
        // 全局公共奖池
        if (settings.globalLootEnabled) {
            for (String globalName : settings.globalLootTables) {
                LootTable global = plugin.getLootManager().getTable(globalName);
                if (global != null && global.isEnabled() && global.isAvailableTo(player)) {
                    result.merge(plugin.getLootManager().getRoller().roll(global, player, plugin.getLootManager()));
                }
            }
        }
        if (result.isEmpty()) {
            releasePointLock(point.key(), playerId);
            plugin.getMessages().send(player, "search.empty");
            Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
            return false;
        }

        // 对外 API 事件：允许其它插件修改或取消战利品
        com.xrsearch.api.event.XrLootEvent lootEvent =
                new com.xrsearch.api.event.XrLootEvent(player, table, result);
        try {
            Bukkit.getPluginManager().callEvent(lootEvent);
        } catch (Throwable exception) {
            plugin.getLogger().log(Level.WARNING, "XrLootEvent 监听器异常: " + exception.getMessage(), exception);
        }
        // 外部插件可以直接操作事件里的物品/命令列表，事件结束后必须重新校正上限与品质对齐，
        // 否则超过 45 件时会话永远无法完成，或者金额/命令无界增长。
        result.normalize();
        if (lootEvent.isCancelled() || lootEvent.getResult().isEmpty()) {
            releasePointLock(point.key(), playerId);
            return false;
        }

        // 扣费。paid 必须在 try 外可见：扣费成功后哪怕只是提示消息抛异常，
        // 也必须走退款路径，不能让窄窗口异常吞掉玩家的钱。
        boolean paid = false;
        if (cost > 0) {
            if (!VaultHook.withdraw(player, cost)) {
                releasePointLock(point.key(), playerId);
                plugin.getMessages().send(player, "general.no-economy");
                return false;
            }
            paid = true;
        }

        SearchSession session = null;
        try {
            if (paid) {
                plugin.getMessages().send(player, "search.paid", "cost", String.valueOf(cost));
            }
            session = new SearchSession(plugin, player, point, table, result, cost);
            // 正常路径下这里必为空；一旦已有会话，绝不能用 put 覆盖。
            // 覆盖会让旧会话失去 map 引用，却仍持有界面/点位锁和结算责任。
            SearchSession previous = sessions.putIfAbsent(playerId, session);
            if (previous != null) {
                // 新会话尚未 open，立即按取消路径退款。
                // 注意：如果 previous 绑定的正是同一个点位，点位锁属于 previous；
                // 这里无条件释放会拆掉正在进行的旧会话锁，让第三个玩家可重复开箱。
                // 只有 previous 在不同点位时，本次 acquirePointLock 拿到的才是孤儿锁，
                // 必须释放，避免该点位永久锁死。
                SearchPoint previousPoint = previous.getPoint();
                boolean samePoint = previousPoint != null
                        && point.key().equals(previousPoint.key());
                if (!samePoint) {
                    releasePointLock(point.key(), playerId);
                }
                session.endQuietly();
                plugin.getMessages().send(player, "search.already-open");
                return false;
            }
            session.open();
            return true;
        } catch (Throwable exception) {
            if (session != null) {
                // 先让会话完成退款/剩余物结算，再在 finally 中释放会话与点位锁。
                // 反过来的顺序会让另一个玩家在本会话结算完成前抢到同一地点，
                // 旧会话随后又把冷却/剩余物写回，形成极难复现的并发窗口。
                try {
                    // 会话内部会关闭属于本会话的界面、退还花费并清理点位锁；
                    // 不能在 session == null 时无条件 player.closeInventory()，否则创建失败
                    // 会把玩家当前打开的其他插件界面一并关掉。
                    session.endQuietly();
                } finally {
                    removeSession(player, session);
                    // sessions.put 本身失败时 removeSession 找不到当前会话，点位锁会残留；
                    // 确认该玩家已无会话后再释放，避免误删同一监视器内刚建立的新会话锁。
                    if (!sessions.containsKey(playerId)) {
                        releasePointLock(point.key(), playerId);
                    }
                }
            } else {
                sessions.remove(playerId);
                releasePointLock(point.key(), playerId);
            }
            plugin.getLogger().log(Level.WARNING, "打开搜刮界面失败: " + exception.getMessage(), exception);
            if (session == null && paid && VaultHook.isEnabled()) {
                try {
                    if (!VaultHook.deposit(player, cost)) {
                        plugin.getLogger().warning("搜刮创建失败后退款失败，玩家: " + player.getName()
                                + "，金额: " + cost);
                    }
                } catch (Throwable refundError) {
                    plugin.getLogger().warning("搜刮创建失败后退款异常: " + refundError.getMessage());
                }
            }
            plugin.getMessages().send(player, "search.failed");
            return false;
        }
    }

    /** 处理搜刮界面的点击 */
    public void handleClick(InventoryClickEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (!(holder instanceof SearchHolder)) {
            return;
        }
        SearchSession session = ((SearchHolder) holder).getSession();
        if (session != null) {
            // 复用已经取到的顶层 Holder，避免每次点击重复创建视图包装对象。
            session.handleClick(event, holder);
        }
    }

    /** 处理搜刮界面的关闭 */
    public void handleClose(InventoryCloseEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (!(holder instanceof SearchHolder)) {
            return;
        }
        SearchSession session = ((SearchHolder) holder).getSession();
        if (session != null) {
            session.handleClose(event);
        }
    }

    /** 玩家受伤时调用 */
    public void handleDamage(Player player, double damage) {
        if (player == null) {
            return;
        }
        SearchSession session = sessions.get(player.getUniqueId());
        if (session == null || session.isFinished() || session.isEnded()) {
            return;
        }
        // 一次事件只取一次配置快照，避免连续读两次 volatile settings。
        SettingsSnapshot snapshot = settings;
        if (!snapshot.cancelOnDamage) {
            return;
        }
        if (damage >= snapshot.cancelDamageThreshold) {
            session.onDamage();
        }
    }

    /** 取玩家当前的会话 */
    public SearchSession getSession(Player player) {
        if (player == null) {
            return null;
        }
        return sessions.get(player.getUniqueId());
    }

    /** 只移除指定会话，避免旧会话把玩家新开的会话误删 */
    public void removeSession(Player player, SearchSession expected) {
        if (player == null || expected == null) {
            return;
        }
        UUID playerId = player.getUniqueId();
        synchronized (pointLockMonitor) {
            SearchSession current = sessions.get(playerId);
            if (current != expected) {
                return;
            }
            SearchPoint point = current.getPoint();
            if (point != null) {
                pointLocks.releaseLocked(point.key(), playerId);
            }
            // 点位锁与会话一起在同一把监视器内移除；startSearchInternal 的取锁也走同一把锁，
            // 因此不会再出现“旧会话删掉新会话点位锁”的窗口。
            sessions.removeIfSame(playerId, expected);
        }
    }

    /** 插件关闭时清理全部会话 */
    public void shutdown() {
        if (Compat.isFolia()) {
            // Folia 全局线程不能直接改玩家背包/经验条/界面；逐玩家回到区域线程结束，
            // 并等待清理完成，避免关服时留下半结算的会话。
            try {
                endAllSessions("search.cancelled");
            } catch (Throwable failure) {
                // 关服阶段单个会话/区域异常不能阻断后续存储关闭，但必须留下原因。
                plugin.getLogger().warning("关闭 Folia 搜刮会话失败: " + safeMessage(failure));
            }
        } else {
            for (SearchSession session : sessions.snapshotList()) {
                try {
                    session.endQuietly();
                } catch (Throwable failure) {
                    plugin.getLogger().warning("关闭搜刮会话失败（"
                            + playerName(session) + "）: " + safeMessage(failure));
                }
            }
        }
        sessions.clear();
        pointLocks.clear();
        fallbackClear();
    }

    /**
     * 插件重载前结束全部搜刮会话，避免旧点位/旧表对象被清空后界面悬空。
     *
     * @return 是否确认所有会话都已结束；Folia 下返回值可能为 false（玩家区域线程卡住/已销毁），
     * 调用方应放弃重载，避免旧会话在重载后继续写旧点位冷却。
     */
    public boolean endAllSessions(String messagePath) {
        List<SearchSession> snapshot = sessions.snapshotList();
        if (snapshot.isEmpty()) {
            return true;
        }
        if (Compat.isFolia()) {
            // Folia 的全局线程不能直接 closeInventory/改经验条；逐玩家回到区域线程。
            // 不立即 clear：cancel 在各自区域线程里 removeSession 并释放点位锁，
            // 否则旧界面还没关掉就把 map 清空，可能让同一玩家同时开出第二个会话。
            final CountDownLatch done = new CountDownLatch(snapshot.size());
            for (final SearchSession session : snapshot) {
                final Player player = session.getPlayer();
                if (player == null || !player.isOnline()) {
                    try {
                        session.endQuietly();
                    } catch (Throwable failure) {
                        plugin.getLogger().warning("结束离线搜刮会话失败（"
                                + playerName(session) + "）: " + safeMessage(failure));
                    } finally {
                        done.countDown();
                    }
                    continue;
                }
                try {
                    if (Scheduler.isOwnedByCurrentRegion(player)) {
                        // 玩家命令/事件通常就在自己的区域线程执行；此时再排队会等到下一 tick，
                        // 而当前线程正等待 latch，会自锁到 10 秒超时。直接在本线程结束即可。
                        try {
                            session.cancel(messagePath);
                        } catch (Throwable failure) {
                            plugin.getLogger().warning("结束搜刮会话失败（"
                                    + playerName(session) + "）: " + safeMessage(failure));
                        } finally {
                            done.countDown();
                        }
                        continue;
                    }
                    Scheduler.TaskHandle handle = Scheduler.runFor(player, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                session.cancel(messagePath);
                            } catch (Throwable failure) {
                                plugin.getLogger().warning("结束搜刮会话失败（"
                                        + playerName(session) + "）: " + safeMessage(failure));
                            } finally {
                                done.countDown();
                            }
                        }
                    });
                    if (handle == null || !handle.isScheduled()) {
                        // 玩家区域已销毁：任务不会执行，不能一直等到超时才发现。
                        done.countDown();
                    }
                } catch (Throwable failure) {
                    plugin.getLogger().warning("调度搜刮会话结束任务失败（"
                            + playerName(session) + "）: " + safeMessage(failure));
                    done.countDown();
                }
            }
            // 全局 tick 线程不能等待玩家区域任务：玩家若位于全局区域，
            // EntityScheduler 会把任务排到当前线程，latch 永远等不到，最终触发看门狗。
            // 这里只投递关闭任务并立即返回，由调用方放弃本次重载，玩家界面会在下一 tick 关闭。
            if (Scheduler.isGlobalTickThread()) {
                if (!sessions.isEmpty()) {
                    plugin.getLogger().warning("Folia 全局线程不等待搜刮会话结束，已投递关闭任务并放弃本次重载。");
                }
                return sessions.isEmpty();
            }
            try {
                if (!done.await(10L, TimeUnit.SECONDS)) {
                    plugin.getLogger().warning("等待 Folia 搜刮会话结束超时，已放弃本次重载。");
                }
            } catch (InterruptedException interrupted) {
                // 共享线程不能保留中断标记：清除后明确放弃本次等待，
                // 由 sessions.isEmpty() 判断是否允许继续重载。
                Thread.interrupted();
                plugin.getLogger().warning("等待 Folia 搜刮会话结束被中断，已清理中断标记并放弃本次重载。");
            }
            // 只有 map 真的空了才允许继续重载；旧会话不能再触碰新加载的点位。
            return sessions.isEmpty();
        }
        for (SearchSession session : snapshot) {
            try {
                session.cancel(messagePath);
            } catch (Throwable failure) {
                // 最后以 sessions 是否真的清空为准，不能强行清表后带病重载。
                plugin.getLogger().warning("结束搜刮会话失败（"
                        + playerName(session) + "）: " + safeMessage(failure));
            }
        }
        return sessions.isEmpty();
    }

    /** 当前正在搜刮的人数 */
    public int activeSessions() {
        return sessions.size();
    }

    /** 指定点位是否有进行中的会话；用于拒绝会破坏会话结算的改绑/解绑。 */
    public boolean hasActiveSessionAt(String pointKey) {
        if (pointKey == null) {
            return false;
        }
        for (SearchSession session : sessions.values()) {
            try {
                if (session.getPoint() != null && pointKey.equals(session.getPoint().key())) {
                    return true;
                }
            } catch (Throwable ignored) {
                // 忽略单个会话异常，继续检查
            }
        }
        return false;
    }

    /**
     * 指定表是否有进行中的会话。
     * <p>
     * 删除表文件前必须检查：会话已经抽完奖并持有旧 LootTable 对象，
     * 删除后 markLooted() 找不到表会跳过冷却，active 点位也会被 unlink；
     * 这会让管理员在有人搜刮时误删表，产生“奖励已发但冷却丢失”的窗口。
     * 多表点位按包含关系检查，副表也不能在会话进行中删除。
     */
    private static String playerName(SearchSession session) {
        try {
            return session != null && session.getPlayer() != null
                    ? session.getPlayer().getName() : "已离线玩家";
        } catch (Throwable ignored) {
            return "未知玩家";
        }
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty()
                ? failure.getClass().getSimpleName() : message;
    }

    public boolean hasActiveSessionForTable(String tableName) {
        if (tableName == null || tableName.trim().isEmpty()) {
            return false;
        }
        for (SearchSession session : sessions.values()) {
            try {
                SearchPoint point = session.getPoint();
                if (point != null && containsTable(point, tableName)) {
                    return true;
                }
                // 点位可能在会话开始后被重载/改绑；会话自己持有的表才是真正会写冷却的表，
                // 只检查 point 当前绑定会漏掉这类窗口。
                LootTable sessionTable = session.getTable();
                if (sessionTable != null && sessionTable.getName().equalsIgnoreCase(tableName)) {
                    return true;
                }
            } catch (Throwable ignored) {
                // 忽略单个会话异常，继续检查
            }
        }
        return false;
    }
}
