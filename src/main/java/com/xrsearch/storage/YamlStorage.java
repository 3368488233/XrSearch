package com.xrsearch.storage;

import com.xrsearch.compat.Scheduler;
import com.xrsearch.util.FileUtil;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import com.xrsearch.XrSearchContext;

import java.io.File;
import java.util.logging.Logger;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * YAML 存储。
 * <p>
 * 数据保存在 plugins/XrSearch/data.yml，结构如下：
 * <pre>
 * players:
 *   uuid:
 *     "world:100:64:200": 1700000000000
 * </pre>
 * 适合单机服或小服使用。数据量很大时建议换 MySQL。
 */
public final class YamlStorage implements Storage {

    private final File dataFolder;
    private final Logger logger;
    private final Map<UUID, Map<String, Long>> data = new ConcurrentHashMap<UUID, Map<String, Long>>();
    /** 只保护“取分组/建分组”这一小段；锁专用对象，不去锁并发容器本身。 */
    private final Object groupLock = new Object();
    private File file;
    private volatile boolean dirty = false;
    private volatile boolean lastWriteFailed = false;
    private volatile boolean closed = false;
    private volatile Scheduler.TaskHandle saveTask;
    /** data.yml 损坏时未知冷却按“存储错误”失败关闭，不能把丢失的记录当成 0 冷却。 */
    private volatile boolean loadFailed = false;
    private long version = 0L;
    private volatile long writtenVersion = 0L;
    /**
     * 数据变更代数。save() 先取快照再清 dirty；如果并发写入落在“取快照之后、清 dirty 之前”，
     * 只靠 dirty 布尔会被覆盖成 false，记录要等到关服才落盘。代数让写线程在落盘后
     * 重新比较一次，发现快照后又发生过变更就再排一次保存。
     */
    private final AtomicLong mutationVersion = new AtomicLong();
    private final Object fileWriteLock = new Object();

    public YamlStorage(XrSearchContext plugin) {
        this(plugin.getDataFolder(), plugin.getLogger());
    }

    /** 测试/内嵌构造：只依赖数据目录与日志，不依赖运行中的 JavaPlugin。 */
    YamlStorage(File dataFolder, Logger logger) {
        this.dataFolder = dataFolder;
        this.logger = logger;
    }

    @Override
    public void init() {
        file = new File(dataFolder, "data.yml");
        closed = false;
        loadFailed = false;
        if (!file.exists()) {
            data.clear();
            return;
        }
        // 先解析到临时容器；格式错误时保留内存里已有的冷却数据，避免一次坏文件清空。
        Map<UUID, Map<String, Long>> parsed = new LinkedHashMap<UUID, Map<String, Long>>();
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection players = configuration.getConfigurationSection("players");
        if (players == null) {
            // 0 字节是旧版本保存“空冷却库”的合法结果（YamlConfiguration 对空配置
            // 会写出 0 字节文件），不能把它误判成磁盘损坏。若内存里已有记录，
            // 说明是运行中文件被截断，仍按失败关闭并保留旧数据。
            if (file.length() == 0L && !hasRecords(data)) {
                loadFailed = false;
                logger.info("data.yml 为空，按全新空冷却库处理。");
                return;
            }
            // 非空文件但没有 players 节点：宁可保留旧数据，也不能因格式损坏清空冷却。
            // 对内存里也没有记录的未知键按存储错误失败关闭，避免损坏文件被当成“全服无冷却”。
            loadFailed = true;
            if (hasRecords(data)) {
                logger.warning("data.yml 缺少 players 节点或格式错误，保留当前内存冷却数据，未知冷却按失败关闭。");
            } else {
                data.clear();
                logger.warning("data.yml 格式错误，未知冷却按失败关闭；请恢复备份或删除该文件后重启。");
            }
            return;
        }
        boolean incomplete = false;
        for (String uuidText : players.getKeys(false)) {
            try {
                UUID uuid = UUID.fromString(uuidText);
                ConfigurationSection records = players.getConfigurationSection(uuidText);
                if (records == null) {
                    incomplete = true;
                    continue;
                }
                Map<String, Long> map = new ConcurrentHashMap<String, Long>(readRecords(records));
                parsed.put(uuid, map);
            } catch (Throwable ignored) {
                // 跳过损坏的 UUID，但标记数据不完整，未知记录必须失败关闭。
                incomplete = true;
            }
        }
        if (players.getKeys(false).isEmpty()) {
            // players: {} 是合法空库；但内存里已有记录时，空配置更可能是文件被截断，
            // 必须保留旧数据并失败关闭，不能让一次损坏把全服冷却清空。
            if (hasRecords(data)) {
                loadFailed = true;
                logger.warning("data.yml 的 players 节点为空，保留当前内存冷却数据，未知冷却按失败关闭。");
                return;
            }
            loadFailed = false;
            data.clear();
            return;
        }
        if (!players.getKeys(false).isEmpty() && parsed.isEmpty()) {
            loadFailed = true;
            logger.warning("data.yml 的玩家记录全部无法解析，保留当前内存冷却数据，未知冷却按失败关闭。");
            return;
        }
        if (incomplete) {
            loadFailed = true;
            logger.warning("data.yml 含损坏的玩家记录，已忽略损坏项；未知冷却按失败关闭。");
        }
        data.clear();
        data.putAll(parsed);
    }

    @Override
    public void close() {
        // 关服时调度器的异步任务随时可能被取消，必须同步写盘。
        // 重复 close 时直接返回，不能让第二次空快照覆盖已经写好的 data.yml。
        if (closed) {
            return;
        }
        closed = true;
        saveNow();
        // 极小窗口：setLastLoot 已通过 closed 检查、但在第一次快照后才完成 map.put。
        // 第二次同步快照把这类记录也纳入，随后才清空内存。
        if (dirty) {
            saveNow();
        }
        data.clear();
    }

    @Override
    public long getLastLoot(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null) {
            return 0L;
        }
        Map<String, Long> map = data.get(uuid);
        if (map == null) {
            return loadFailed ? Storage.ERROR : 0L;
        }
        Long value = map.get(pointKey);
        if (value == null) {
            return loadFailed ? Storage.ERROR : 0L;
        }
        return value;
    }

    @Override
    public boolean setLastLoot(UUID uuid, String pointKey, long time) {
        if (closed || uuid == null || pointKey == null) {
            return false;
        }
        try {
            Map<String, Long> map = data.get(uuid);
            if (map == null) {
                // 两个并发写入者不能各自创建一张 map 后互相覆盖；只在创建阶段加锁。
                synchronized (groupLock) {
                    map = data.get(uuid);
                    if (map == null) {
                        map = new ConcurrentHashMap<String, Long>();
                        data.put(uuid, map);
                    }
                }
            }
            map.put(pointKey, time);
            mutationVersion.incrementAndGet();
            dirty = true;
            scheduleSave();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void remove(UUID uuid, String pointKey) {
        if (closed || uuid == null || pointKey == null) {
            return;
        }
        Map<String, Long> map = data.get(uuid);
        if (map != null && map.remove(pointKey) != null) {
            mutationVersion.incrementAndGet();
            dirty = true;
            scheduleSave();
        }
    }

    @Override
    public int remove(UUID uuid, Collection<String> pointKeys) {
        if (closed || uuid == null || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        Map<String, Long> map = data.get(uuid);
        if (map == null) {
            return 0;
        }
        int count = 0;
        for (String key : pointKeys) {
            if (key != null && map.remove(key) != null) {
                count++;
            }
        }
        if (count > 0) {
            mutationVersion.incrementAndGet();
            dirty = true;
            scheduleSave();
        }
        return count;
    }

    @Override
    public int removePoints(Collection<String> pointKeys) {
        if (closed || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        int count = 0;
        Set<String> keys = new HashSet<String>();
        for (String key : pointKeys) {
            if (key != null) {
                keys.add(key);
            }
        }
        for (Map<String, Long> map : data.values()) {
            // 按实际记录遍历，而不是对每个待删键都扫一遍整张玩家表；
            // 1000 名玩家 × 10000 个点位时，后者会产生一千万次无效查找。
            for (Map.Entry<String, Long> entry : map.entrySet()) {
                if (keys.contains(entry.getKey())
                        && map.remove(entry.getKey(), entry.getValue())) {
                    count++;
                }
            }
        }
        if (count > 0) {
            mutationVersion.incrementAndGet();
            dirty = true;
            save();
        }
        return count;
    }

    @Override
    public int clearAll() {
        int count = 0;
        for (Map<String, Long> map : data.values()) {
            count += map.size();
        }
        data.clear();
        mutationVersion.incrementAndGet();
        dirty = true;
        save();
        return count;
    }

    @Override
    public int clean(long before, Collection<String> preserveKeys) {
        Set<String> preserve = preserveKeys == null
                ? java.util.Collections.<String>emptySet() : new HashSet<String>(preserveKeys);
        int count = 0;
        for (Map<String, Long> map : data.values()) {
            // ConcurrentHashMap 的迭代器删除语义在不同 JDK 实现上并不值得依赖；
            // 先收集再按旧值精确删除，避免并发写入被误删。
            java.util.List<Map.Entry<String, Long>> expired =
                    new java.util.ArrayList<Map.Entry<String, Long>>();
            for (Map.Entry<String, Long> entry : map.entrySet()) {
                if (entry.getValue() < before && !preserve.contains(entry.getKey())) {
                    expired.add(entry);
                }
            }
            for (Map.Entry<String, Long> entry : expired) {
                if (map.remove(entry.getKey(), entry.getValue())) {
                    count++;
                }
            }
        }
        if (count > 0) {
            mutationVersion.incrementAndGet();
            dirty = true;
            save();
        }
        return count;
    }

    @Override
    public synchronized void save() {
        // close() 之后 data 已清空；异步重试不能再写出空文件覆盖最终快照。
        if (closed) {
            return;
        }
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        if (!dirty || file == null) {
            return;
        }
        final long snapshotMutationVersion = mutationVersion.get();
        final Map<UUID, Map<String, Long>> snapshot = snapshot();
        dirty = false;
        final File target = file;
        final long writeVersion = ++version;
        Runnable writer = new Runnable() {
            @Override
            public void run() {
                write(snapshot, target, writeVersion, snapshotMutationVersion);
            }
        };
        // 写文件放到异步线程，避免卡主线程；Folia 走 AsyncScheduler。
        // 调度失败时保留 dirty，绝不退回调用线程写盘；关服 close() 会同步 saveNow。
        try {
            Scheduler.runAsync(writer);
        } catch (Throwable failure) {
            dirty = true;
            scheduleSave();
        }
    }

    /** 合并短时间内的冷却写入，避免每次搜刮都单独写一次 data.yml */
    private synchronized void scheduleSave() {
        if (closed || file == null || saveTask != null) {
            return;
        }
        try {
            saveTask = Scheduler.runLater(new Runnable() {
                @Override
                public void run() {
                    saveTask = null;
                    save();
                }
            }, 20L);
        } catch (Throwable ignored) {
            // 关服阶段调度器拒绝任务时由 close()/saveNow() 同步兜底
            saveTask = null;
        }
    }

    /** 同步写盘（关服/异步落盘失败兜底），返回是否真正写成功。 */
    public synchronized boolean saveNow() {
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        if (file == null) {
            return false;
        }
        long snapshotMutationVersion = mutationVersion.get();
        Map<UUID, Map<String, Long>> snapshot = snapshot();
        dirty = false;
        return write(snapshot, file, ++version, snapshotMutationVersion);
    }

    /**
     * YAML 写入也必须在真正落盘后才回调成功：不能先把内存改动当成功返回，
     * 否则只读磁盘/磁盘满时上层会以为冷却已经持久化。写盘在异步线程执行。
     */
    @Override
    public void setLastLootAsync(final UUID uuid, final String pointKey, final long time,
                                 final Consumer<Boolean> callback) {
        boolean accepted = false;
        try {
            if (!closed && uuid != null && pointKey != null) {
                Map<String, Long> map = data.get(uuid);
                if (map == null) {
                    synchronized (groupLock) {
                        map = data.get(uuid);
                        if (map == null) {
                            map = new ConcurrentHashMap<String, Long>();
                            data.put(uuid, map);
                        }
                    }
                }
                map.put(pointKey, time);
                mutationVersion.incrementAndGet();
                dirty = true;
                accepted = true;
            }
        } catch (Throwable ignored) {
            accepted = false;
        }
        final boolean canWrite = accepted;
        Runnable writer = new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                if (canWrite) {
                    try {
                        ok = saveNow();
                    } catch (Throwable failure) {
                        ok = false;
                    }
                }
                if (callback != null) {
                    try {
                        callback.accept(ok);
                    } catch (Throwable ignored) {
                        // 回调异常不影响存储状态
                    }
                }
            }
        };
        try {
            Scheduler.runAsync(writer);
        } catch (Throwable failure) {
            // 调度器拒绝：失败关闭，保留 dirty；不能谎报成功。
            dirty = true;
            lastWriteFailed = true;
            scheduleSave();
            if (callback != null) {
                callback.accept(false);
            }
        }
    }

    /** 是否存在真实冷却记录；data 里可能残留空 UUID 分组，不能只看外层 Map 是否为空。 */
    private static boolean hasRecords(Map<UUID, Map<String, Long>> source) {
        if (source == null || source.isEmpty()) {
            return false;
        }
        for (Map<String, Long> records : source.values()) {
            if (records != null && !records.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private Map<UUID, Map<String, Long>> snapshot() {
        Map<UUID, Map<String, Long>> snapshot = new LinkedHashMap<UUID, Map<String, Long>>();
        for (Map.Entry<UUID, Map<String, Long>> entry : data.entrySet()) {
            snapshot.put(entry.getKey(), new LinkedHashMap<String, Long>(entry.getValue()));
        }
        return snapshot;
    }

    private boolean write(Map<UUID, Map<String, Long>> snapshot, File target, long writeVersion,
                       long snapshotMutationVersion) {
        boolean failed = false;
        boolean needAnotherWrite = false;
        synchronized (fileWriteLock) {
            // 旧的异步快照不能覆盖关服时同步写入的新数据
            if (writeVersion < writtenVersion) {
                return true;
            }
            try {
                YamlConfiguration configuration = new YamlConfiguration();
                // 即使没有任何冷却记录也写出 players 节点，避免 YamlConfiguration
                // 把空配置保存成 0 字节文件；下次启动可以明确区分“合法空库”和损坏文件。
                configuration.set("players", new LinkedHashMap<String, Object>());
                for (Map.Entry<UUID, Map<String, Long>> entry : snapshot.entrySet()) {
                    String base = "players." + entry.getKey().toString();
                    for (Map.Entry<String, Long> record : entry.getValue().entrySet()) {
                        configuration.set(base + "." + encodeKey(record.getKey()), record.getValue());
                    }
                }
                FileUtil.saveYaml(configuration, target);
                writtenVersion = writeVersion;
                lastWriteFailed = false;
                // 快照生成后只要又有写入，dirty 就必须重新置位；否则 save() 清掉的 dirty
                // 会把这批新记录藏到下一次关服/手动保存。
                if (mutationVersion.get() != snapshotMutationVersion) {
                    dirty = true;
                }
                needAnotherWrite = dirty;
            } catch (Throwable exception) {
                logger.warning("保存 data.yml 失败: " + exception.getMessage());
                dirty = true;
                lastWriteFailed = true;
                failed = true;
            }
        }
        // 锁外回调：saveNow() 持有存储对象锁等待 fileWriteLock，而这里的重试需要对象锁。
        if (failed) {
            scheduleSave();
        } else if (needAnotherWrite) {
            save();
        }
        return !failed;
    }

    /**
     * 读取一个 UUID 下的冷却记录。
     * 旧版没有编码世界名里的“.”，YAML 会把 world.name:x:y:z 拆成嵌套节点；
     * 这里递归还原成完整点位 key，避免升级后旧冷却记录全部失效。
     */
    static Map<String, Long> readRecords(ConfigurationSection section) {
        Map<String, Long> result = new LinkedHashMap<String, Long>();
        if (section != null) {
            collectRecords(section, "", result, 0);
        }
        return result;
    }

    private static void collectRecords(ConfigurationSection section, String prefix,
                                       Map<String, Long> result, int depth) {
        // data.yml 是插件自己的数据文件，正常层级只有 players.<uuid>.<key>；
        // 限制递归深度，避免恶意/损坏文件用极深嵌套导致 StackOverflowError。
        if (section == null || depth > 16) {
            return;
        }
        for (String key : section.getKeys(false)) {
            String path = prefix.isEmpty() ? key : prefix + "." + key;
            ConfigurationSection child = section.getConfigurationSection(key);
            if (child != null) {
                collectRecords(child, path, result, depth + 1);
            } else if (section.isSet(key)) {
                result.put(decodeKey(path), section.getLong(key, 0L));
            }
        }
    }

    private static String encodeKey(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("%", "%25").replace(".", "%2E");
    }

    static String decodeKey(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("%2E", ".").replace("%25", "%");
    }

    @Override
    public String name() {
        return "YAML";
    }
}
