package com.xrsearch.search;

import com.xrsearch.XrSearch;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.util.FileUtil;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * points.yml 持久化。
 * <p>
 * 负责加载/快照/异步写盘/失败重试，不参与搜刮业务。
 * 点位与虚拟映射通过 {@link PointRepository} 整体替换；写入失败时的冷却兜底
 * 由 {@link FallbackCooldownStore} 持有，本类只负责在成功加载后裁剪不可达键。
 */
final class SearchPersistence {

    private static final int MAX_VIRTUAL_TABLES = 20000;

    private final XrSearch plugin;
    private final File file;
    private final PointRepository points;
    private final FallbackCooldownStore fallback;

    private volatile boolean virtualLimitWarned = false;
    private long saveVersion = 0L;
    private volatile long writtenVersion = 0L;
    /** 点位文件写入锁：磁盘 IO 不能占用管理器对象锁。 */
    private final Object fileWriteLock = new Object();
    private volatile Scheduler.TaskHandle saveTask;
    private volatile boolean saveDirty = false;
    /** 已交给异步线程、但尚未写完的快照数；重载前必须等它们落盘或同步重写。 */
    private final AtomicInteger pendingWrites = new AtomicInteger();

    SearchPersistence(XrSearch plugin, File file, PointRepository points, FallbackCooldownStore fallback) {
        this.plugin = plugin;
        this.file = file;
        this.points = points;
        this.fallback = fallback;
    }

    /** 加载 points.yml；文件读写共用 fileWriteLock，避免旧快照在重载后覆盖新文件。 */
    synchronized void load() {
        synchronized (fileWriteLock) {
            loadLocked();
        }
    }

    private void loadLocked() {
        // 记住重载前的脏状态：如果文件损坏而保留旧内存点位，旧的未落盘改动不能丢。
        final boolean dirtyBefore = saveDirty;
        saveDirty = false;
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        saveVersion++;
        // 作废 load 之前尚未落盘的旧异步快照，避免旧数据覆盖重载后的 points.yml。
        writtenVersion = saveVersion;
        if (!file.exists()) {
            points.clear();
            points.virtualClear();
            fallback.clear();
            return;
        }
        // 先解析到临时容器，完整成功后再替换内存引用。
        Map<String, SearchPoint> parsedPoints = new LinkedHashMap<String, SearchPoint>();
        Map<String, String> parsedVirtual = new LinkedHashMap<String, String>();
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(file);
        if (file.length() == 0L) {
            plugin.getLogger().warning("points.yml 为空文件，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        if (file.length() > 0L && configuration.getKeys(false).isEmpty()) {
            plugin.getLogger().warning("points.yml 为空或格式错误，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        if (configuration.contains("points") && !configuration.isList("points")) {
            plugin.getLogger().warning("points.yml 的 points 节点不是列表，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        if (file.length() > 0L && !configuration.contains("points")) {
            plugin.getLogger().warning("points.yml 缺少 points 节点，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        // 只取一次列表再自行筛选 Map，避免 getMapList + getList 对 10000 个点位做两遍解析。
        List<?> rawList = configuration.getList("points");
        if (rawList == null) {
            plugin.getLogger().warning("points.yml 的 points 节点无法解析，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        List<Map<?, ?>> list = new ArrayList<Map<?, ?>>(rawList.size());
        for (Object element : rawList) {
            if (element instanceof Map) {
                list.add((Map<?, ?>) element);
            }
        }
        if (!rawList.isEmpty() && list.isEmpty()) {
            plugin.getLogger().warning("points.yml 的 points 元素不是键值对，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        for (Map<?, ?> map : list) {
            try {
                Object worldObject = map.get("world");
                Object tableObject = map.get("table");
                if (!(worldObject instanceof String) || !(tableObject instanceof String)) {
                    continue;
                }
                String world = ((String) worldObject).trim();
                Integer x = coordinate(map.get("x"));
                Integer y = coordinate(map.get("y"));
                Integer z = coordinate(map.get("z"));
                String table = ((String) tableObject).trim();
                if (x == null || y == null || z == null
                        || "null".equals(world) || world.isEmpty() || world.length() > 128
                        || "null".equals(table) || table.trim().isEmpty()
                        || table.length() > SearchPoint.MAX_TABLE_SPEC_LENGTH
                        || (table.indexOf(',') < 0 && table.length() > 64)
                        || SearchPoint.canonicalTable(table).isEmpty()) {
                    continue;
                }
                SearchPoint point = new SearchPoint(world, x, y, z, table);
                Object tier = map.get("tier");
                if (tier != null) {
                    String tierText = String.valueOf(tier).trim();
                    point.setTier(tierText.length() > 64 ? tierText.substring(0, 64) : tierText);
                }
                Object enabled = map.get("enabled");
                if (enabled != null) {
                    point.setEnabled(Boolean.parseBoolean(String.valueOf(enabled)));
                }
                Object reset = map.get("global-reset");
                if (reset != null) {
                    point.setGlobalResetAt(globalResetValue(reset));
                }
                parsedPoints.put(point.key(), point);
            } catch (Throwable exception) {
                plugin.getLogger().warning("读取搜刮点失败: " + exception.getMessage());
            }
        }
        if (!list.isEmpty() && parsedPoints.isEmpty()) {
            plugin.getLogger().warning("points.yml 中的点位全部无法解析，保留当前内存点位。");
            restoreDirtyAfterInvalidLoad(dirtyBefore);
            return;
        }
        ConfigurationSection virtualSection = configuration.getConfigurationSection("virtual-tables");
        if (configuration.contains("virtual-tables") && virtualSection == null) {
            plugin.getLogger().warning("points.yml 的 virtual-tables 不是配置节，保留旧虚拟点映射。");
            parsedVirtual.putAll(points.virtualSnapshot());
        } else if (virtualSection == null) {
            parsedVirtual.putAll(points.virtualSnapshot());
        }
        if (virtualSection != null) {
            readVirtualTables(virtualSection, "", parsedVirtual, 0);
        }
        // 整体替换引用：网页/命令线程要么看到旧点位，要么看到新点位。
        points.replaceAll(parsedPoints);
        points.virtualReplaceAll(parsedVirtual);
        // 成功加载后只保留当前仍存在的点位/虚拟键兜底。
        fallback.retainOnly(parsedPoints.keySet(), parsedVirtual.keySet());
        virtualLimitWarned = false;
        fallback.resetLimitWarning();
        plugin.getLogger().info("已加载 " + points.size() + " 个搜刮点。");
    }

    private void restoreDirtyAfterInvalidLoad(boolean dirtyBefore) {
        saveDirty = dirtyBefore;
        if (dirtyBefore) {
            save();
        }
    }

    private void readVirtualTables(ConfigurationSection section, String prefix,
                                   Map<String, String> target, int depth) {
        if (section == null || depth > 16) {
            return;
        }
        for (Map.Entry<String, Object> entry : section.getValues(false).entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isEmpty()) {
                continue;
            }
            String fullKey = prefix.isEmpty() ? key : prefix + "." + key;
            if (fullKey.startsWith("npc:") || fullKey.startsWith("vote:")
                    || fullKey.startsWith("dispenser:") || fullKey.startsWith("bag:")) {
                continue;
            }
            Object raw = entry.getValue();
            if (raw instanceof ConfigurationSection) {
                readVirtualTables((ConfigurationSection) raw, fullKey, target, depth + 1);
                continue;
            }
            String value = raw == null ? "" : String.valueOf(raw).trim();
            if (!value.isEmpty() && !"null".equalsIgnoreCase(value) && fullKey.length() <= 255
                    && value.length() <= SearchPoint.MAX_TABLE_SPEC_LENGTH) {
                String canonical = SearchPoint.canonicalTable(value);
                if (canonical.isEmpty()) {
                    continue;
                }
                if (target.size() < MAX_VIRTUAL_TABLES || target.containsKey(fullKey)) {
                    target.put(fullKey, canonical);
                } else if (!virtualLimitWarned) {
                    virtualLimitWarned = true;
                    plugin.getLogger().warning("虚拟点映射超过 " + MAX_VIRTUAL_TABLES
                            + " 条，后续新 CE/IA 方块将不再写入 points.yml（冷却仍生效）。");
                }
            }
        }
    }

    /** 解析坐标；缺失/非法/越界返回 null。 */
    private static Integer coordinate(Object value) {
        if (value == null) {
            return null;
        }
        try {
            long parsed;
            if (value instanceof Number) {
                double raw = ((Number) value).doubleValue();
                if (Double.isNaN(raw) || Double.isInfinite(raw)) {
                    return null;
                }
                parsed = (long) raw;
            } else {
                parsed = Long.parseLong(String.valueOf(value).trim());
            }
            if (parsed < Integer.MIN_VALUE || parsed > Integer.MAX_VALUE) {
                return null;
            }
            return (int) parsed;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 解析全局冷却时间戳；NaN/负值按 0 处理，超大值钳制到 Long.MAX_VALUE。 */
    private static long globalResetValue(Object value) {
        if (value == null) {
            return 0L;
        }
        try {
            double parsed = value instanceof Number
                    ? ((Number) value).doubleValue()
                    : Double.parseDouble(String.valueOf(value).trim());
            if (Double.isNaN(parsed) || parsed <= 0.0D) {
                return 0L;
            }
            if (Double.isInfinite(parsed) || parsed >= (double) Long.MAX_VALUE) {
                return Long.MAX_VALUE;
            }
            return (long) parsed;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** 点位保存快照。只复制 8 个原始字段，Map/YAML 组装全部交给异步线程。 */
    private static final class PointSnapshot {
        private final String world;
        private final int x;
        private final int y;
        private final int z;
        private final String table;
        private final String tier;
        private final boolean enabled;
        private final long globalResetAt;

        private PointSnapshot(SearchPoint point) {
            this.world = point.getWorld();
            this.x = point.getX();
            this.y = point.getY();
            this.z = point.getZ();
            this.table = point.getTable();
            this.tier = point.getTier();
            this.enabled = point.isEnabled();
            this.globalResetAt = point.getGlobalResetAt();
        }
    }

    private List<PointSnapshot> snapshotPoints() {
        List<SearchPoint> source = new ArrayList<SearchPoint>(points.values());
        List<PointSnapshot> list = new ArrayList<PointSnapshot>(source.size());
        for (SearchPoint point : source) {
            list.add(new PointSnapshot(point));
        }
        return list;
    }

    /** 标记 points.yml 需要保存；同一秒内多次写入合并成一次异步落盘。 */
    synchronized void save() {
        saveDirty = true;
        if (saveTask != null) {
            return;
        }
        try {
            saveTask = Scheduler.runLater(new Runnable() {
                @Override
                public void run() {
                    saveTask = null;
                    if (!saveDirty) {
                        return;
                    }
                    writeSnapshotAsync();
                }
            }, 20L);
        } catch (Throwable ignored) {
            // 插件正在关闭、调度器已拒绝任务时，直接走异步/同步兜底
            saveTask = null;
            writeSnapshotAsync();
        }
    }

    /** 重载前落盘尚未保存的改动；没有脏数据时不能覆盖管理员刚编辑的 points.yml。 */
    synchronized void flushIfDirty() {
        if (saveDirty || pendingWrites.get() > 0) {
            saveNow();
        }
    }

    /** 管理命令/关服用：立即同步写盘。 */
    synchronized void saveNow() {
        saveDirty = false;
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        writePoints(snapshotPoints(), points.virtualSnapshot(), file, ++saveVersion);
    }

    /** 在锁内取快照并启动异步写。 */
    private synchronized void writeSnapshotAsync() {
        saveDirty = false;
        writeAsync(snapshotPoints(), points.virtualSnapshot());
    }

    private synchronized void writeAsync(List<PointSnapshot> list, Map<String, String> virtualSnapshot) {
        final long writeVersion = ++saveVersion;
        final File target = file;
        pendingWrites.incrementAndGet();
        Runnable writer = new Runnable() {
            @Override
            public void run() {
                try {
                    writePoints(list, virtualSnapshot, target, writeVersion);
                } finally {
                    pendingWrites.decrementAndGet();
                }
            }
        };
        try {
            Scheduler.runAsync(writer);
        } catch (Throwable ignored) {
            writer.run();
        }
    }

    private void writePoints(List<PointSnapshot> list,
                             Map<String, String> virtualSnapshot,
                             File target, long writeVersion) {
        boolean failed = false;
        boolean needAnotherWrite = false;
        synchronized (fileWriteLock) {
            if (writeVersion < writtenVersion) {
                return;
            }
            try {
                List<Map<String, Object>> serialized = new ArrayList<Map<String, Object>>(list.size());
                for (PointSnapshot point : list) {
                    Map<String, Object> map = new LinkedHashMap<String, Object>();
                    map.put("world", point.world);
                    map.put("x", point.x);
                    map.put("y", point.y);
                    map.put("z", point.z);
                    map.put("table", point.table);
                    map.put("tier", point.tier);
                    map.put("enabled", point.enabled);
                    map.put("global-reset", point.globalResetAt);
                    serialized.add(map);
                }
                YamlConfiguration configuration = new YamlConfiguration();
                configuration.set("points", serialized);
                configuration.set("virtual-tables", virtualSnapshot);
                FileUtil.saveYaml(configuration, target);
                writtenVersion = writeVersion;
                needAnotherWrite = saveDirty;
            } catch (Throwable exception) {
                saveDirty = true;
                failed = true;
                plugin.getLogger().warning("保存 points.yml 失败: " + exception.getMessage());
            }
        }
        if (failed) {
            scheduleRetry();
        } else if (needAnotherWrite) {
            try {
                Scheduler.run(new Runnable() {
                    @Override
                    public void run() {
                        if (saveDirty) {
                            save();
                        }
                    }
                });
            } catch (Throwable ignored) {
                // 关服阶段由 saveNow 同步兜底
            }
        }
    }

    /** 写盘失败后的延迟重试；调度器拒绝（关服）时由 saveNow 兜底。 */
    private synchronized void scheduleRetry() {
        if (saveTask != null) {
            return;
        }
        try {
            saveTask = Scheduler.runLater(new Runnable() {
                @Override
                public void run() {
                    saveTask = null;
                    if (saveDirty) {
                        writeSnapshotAsync();
                    }
                }
            }, 100L);
        } catch (Throwable ignored) {
            // 关服阶段调度器会拒绝任务，saveNow 会在 storage 关闭前同步写盘
        }
    }

    /** 等待异步写盘完成（关服用）。返回是否在超时前完成。 */
    boolean awaitPending(long timeoutMillis) {
        long deadline = System.currentTimeMillis() + Math.max(0L, timeoutMillis);
        while (pendingWrites.get() > 0) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(10L);
            } catch (InterruptedException interrupted) {
                Thread.interrupted();
                return pendingWrites.get() == 0;
            }
        }
        return true;
    }
}
