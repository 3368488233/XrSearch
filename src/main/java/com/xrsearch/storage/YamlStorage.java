package com.xrsearch.storage;

import com.xrsearch.compat.ServerThreads;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.util.FileUtil;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import com.xrsearch.XrSearchContext;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * YAML 存储。
 * <p>
 * P0-04/P1-02：关闭、保存与异步写入共用 {@code lifecycleLock} 状态机。关闭时先禁止
 * 新写入和队列任务提交，取得 {@code fileWriteLock} 排空正在执行的写线程，再写入
 * 唯一最终快照并递增代数使旧异步 writer 自动失效；最终快照完成前绝不清空内存。
 * 异步写入通过 20 tick 防抖 + mutationVersion 代数合并，1000 次领奖只落盘一次。
 */
public final class YamlStorage implements Storage {

    private final File dataFolder;
    private final Logger logger;
    private final Map<UUID, Map<String, Long>> data = new ConcurrentHashMap<UUID, Map<String, Long>>();
    private final Object groupLock = new Object();
    /** 生命周期锁：closed/saveTask/dirty/callbacks 状态全部在此保护。 */
    private final Object lifecycleLock = new Object();
    private File file;
    private volatile boolean dirty = false;
    private volatile boolean lastWriteFailed = false;
    private volatile boolean closed = false;
    private boolean saveScheduled = false;
    private volatile boolean loadFailed = false;
    private long version = 0L;
    private volatile long writtenVersion = 0L;
    private final AtomicLong mutationVersion = new AtomicLong();
    /** 生产者在 fileWriteLock 之后才获取 lifecycleLock，顺序固定避免死锁。 */
    private final Object fileWriteLock = new Object();
    /** mutationVersion -> 等待该版本真正落盘的回调；失败时全部回报 false。 */
    private final Map<Long, List<Consumer<Boolean>>> pendingCallbacks = new LinkedHashMap<Long, List<Consumer<Boolean>>>();
    private int pendingWriters = 0;
    private ClaimJournal claimJournal;
    /** P1-02 写放大观测：真实调用 writeFile 写盘的次数（测试与诊断用）。 */
    private final AtomicLong fileWrites = new AtomicLong();

    public YamlStorage(XrSearchContext plugin) {
        this(plugin.getDataFolder(), plugin.getLogger());
    }

    YamlStorage(File dataFolder, Logger logger) {
        this.dataFolder = dataFolder;
        this.logger = logger;
    }

    @Override
    public void init() {
        synchronized (lifecycleLock) {
            file = new File(dataFolder, "data.yml");
            claimJournal = new ClaimJournal(new File(dataFolder, "claims.journal"), logger);
            closed = false;
            loadFailed = false;
            saveScheduled = false;
            pendingCallbacks.clear();
            pendingWriters = 0;
            version = 0L;
            writtenVersion = 0L;
        }
        if (!file.exists()) {
            data.clear();
            return;
        }
        Map<UUID, Map<String, Long>> parsed = new LinkedHashMap<UUID, Map<String, Long>>();
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection players = configuration.getConfigurationSection("players");
        if (players == null) {
            if (file.length() == 0L && !hasRecords(data)) {
                loadFailed = false;
                logger.info("data.yml 为空，按全新空冷却库处理。");
                return;
            }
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
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/YamlStorage.java:112", t);
                incomplete = true;
            }
        }
        if (players.getKeys(false).isEmpty()) {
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

    /**
     * 幂等、并发安全的关闭：禁止新写入、取消防抖任务、排空正在写盘的 writer，
     * 在最终快照完成前保留内存，最后才清理内存并回报等待中的异步回调。
     */
    @Override
    public void close() {
        List<Consumer<Boolean>> callbacks;
        boolean finalOk;
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            saveScheduled = false;
        }
        // 取 fileWriteLock 等待正在执行的旧 writer 收敛；尚未执行的队列任务会在取得锁后
        // 发现 writeVersion < writtenVersion 自动跳过，不会把最终快照覆盖成旧数据或空数据。
        synchronized (fileWriteLock) {
            final Map<UUID, Map<String, Long>> snapshot;
            final long finalVersion;
            final long finalMutation;
            synchronized (lifecycleLock) {
                snapshot = snapshot();
                finalVersion = ++version;
                finalMutation = mutationVersion.get();
            }
            finalOk = file != null && writeFile(snapshot, file);
            synchronized (lifecycleLock) {
                if (finalOk) {
                    writtenVersion = finalVersion;
                    dirty = false;
                    lastWriteFailed = false;
                    if (mutationVersion.get() != finalMutation) {
                        // 关闭后不应再有合法写入，这里兜底：只保留在最终快照中的记录。
                        lastWriteFailed = mutationVersion.get() != finalMutation;
                    }
                } else {
                    lastWriteFailed = true;
                    dirty = true;
                }
                pendingWriters = 0;
                callbacks = new ArrayList<Consumer<Boolean>>();
                for (List<Consumer<Boolean>> list : pendingCallbacks.values()) {
                    callbacks.addAll(list);
                }
                pendingCallbacks.clear();
                // 最终快照已经完成（成功落盘或明确失败），此时才允许清空内存。
                data.clear();
            }
        }
        notifyCallbacks(callbacks, finalOk);
        ClaimJournal journal = claimJournal;
        if (journal != null) {
            journal.close();
        }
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

    private Map<String, Long> groupLocked(UUID uuid) {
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
        return map;
    }

    @Override
    public boolean setLastLoot(UUID uuid, String pointKey, long time) {
        if (uuid == null || pointKey == null) {
            return false;
        }
        synchronized (lifecycleLock) {
            if (closed) {
                return false;
            }
            groupLocked(uuid).put(pointKey, time);
            mutationVersion.incrementAndGet();
            dirty = true;
            scheduleSaveLocked();
            return true;
        }
    }

    @Override
    public void remove(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null) {
            return;
        }
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            Map<String, Long> map = data.get(uuid);
            if (map != null && map.remove(pointKey) != null) {
                mutationVersion.incrementAndGet();
                dirty = true;
                scheduleSaveLocked();
            }
        }
    }

    @Override
    public int remove(UUID uuid, Collection<String> pointKeys) {
        if (uuid == null || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        synchronized (lifecycleLock) {
            if (closed) {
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
                scheduleSaveLocked();
            }
            return count;
        }
    }

    @Override
    public int removePoints(Collection<String> pointKeys) {
        if (pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        synchronized (lifecycleLock) {
            if (closed) {
                return 0;
            }
            Set<String> keys = new HashSet<String>();
            for (String key : pointKeys) {
                if (key != null) {
                    keys.add(key);
                }
            }
            int count = 0;
            for (Map<String, Long> map : data.values()) {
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
                scheduleSaveLocked();
            }
            return count;
        }
    }

    @Override
    public int clearAll() {
        synchronized (lifecycleLock) {
            if (closed) {
                return 0;
            }
            int count = 0;
            for (Map<String, Long> map : data.values()) {
                count += map.size();
            }
            data.clear();
            mutationVersion.incrementAndGet();
            dirty = true;
            scheduleSaveLocked();
            return count;
        }
    }

    @Override
    public int clean(long before, Collection<String> preserveKeys) {
        synchronized (lifecycleLock) {
            if (closed) {
                return 0;
            }
            Set<String> preserve = preserveKeys == null
                    ? java.util.Collections.<String>emptySet() : new HashSet<String>(preserveKeys);
            int count = 0;
            for (Map<String, Long> map : data.values()) {
                List<Map.Entry<String, Long>> expired = new ArrayList<Map.Entry<String, Long>>();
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
                scheduleSaveLocked();
            }
            return count;
        }
    }

    /** 合并窗口：窗口内的连续 mutation 只提交一个异步 writer（P1-02）。 */
    private static final long MERGE_WINDOW_MILLIS = 50L;

    /** 防抖合并：首个 mutation 提交一个异步任务，等待合并窗口后把窗口内全部改动写成一次快照。 */
    private void scheduleSaveLocked() {
        if (closed || file == null || saveScheduled) {
            return;
        }
        saveScheduled = true;
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(MERGE_WINDOW_MILLIS);
                    } catch (InterruptedException interrupted) {
                        Thread.interrupted();
                    }
                    synchronized (lifecycleLock) {
                        saveScheduled = false;
                    }
                    performAsyncWrite();
                }
            });
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/YamlStorage.java:391", t);
            // 关服阶段调度器拒绝任务时由 close() 最终快照兜底；保留 dirty 与回调。
            saveScheduled = false;
        }
    }

    /** 立即触发异步合并写；不会退回调用线程写盘。 */
    @Override
    public void save() {
        synchronized (lifecycleLock) {
            if (closed || file == null || !dirty || saveScheduled) {
                return;
            }
            saveScheduled = true;
        }
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    synchronized (lifecycleLock) {
                        saveScheduled = false;
                    }
                    performAsyncWrite();
                }
            });
        } catch (Throwable failure) {
            synchronized (lifecycleLock) {
                saveScheduled = false;
                lastWriteFailed = true;
            }
            logger.warning("无法调度 data.yml 异步写盘: " + failure.getMessage());
        }
    }

    private void performAsyncWrite() {
        final Map<UUID, Map<String, Long>> snapshot;
        final File target;
        final long writeVersion;
        final long snapshotMutationVersion;
        synchronized (lifecycleLock) {
            if (closed || file == null || !dirty) {
                return;
            }
            snapshotMutationVersion = mutationVersion.get();
            snapshot = snapshot();
            dirty = false;
            target = file;
            writeVersion = ++version;
            pendingWriters++;
        }
        write(snapshot, target, writeVersion, snapshotMutationVersion);
    }

    /** 同步写盘：仅允许未关闭时供测试/显式调用；closed 状态必须拒绝。 */
    public boolean saveNow() {
        final Map<UUID, Map<String, Long>> snapshot;
        final File target;
        final long writeVersion;
        final long snapshotMutationVersion;
        synchronized (lifecycleLock) {
            if (closed || file == null) {
                return false;
            }
            saveScheduled = false;
            snapshotMutationVersion = mutationVersion.get();
            snapshot = snapshot();
            dirty = false;
            target = file;
            writeVersion = ++version;
        }
        synchronized (fileWriteLock) {
            if (writeVersion < writtenVersion) {
                return true;
            }
            boolean ok = writeFile(snapshot, target);
            List<Consumer<Boolean>> callbacks;
            synchronized (lifecycleLock) {
                if (ok) {
                    writtenVersion = writeVersion;
                    lastWriteFailed = false;
                    if (mutationVersion.get() != snapshotMutationVersion) {
                        dirty = true;
                    }
                } else {
                    dirty = true;
                    lastWriteFailed = true;
                }
                callbacks = takeCallbacksLocked(snapshotMutationVersion);
            }
            notifyCallbacks(callbacks, ok);
            return ok;
        }
    }

    @Override
    public void setLastLootAsync(final UUID uuid, final String pointKey, final long time,
                                 final Consumer<Boolean> callback) {
        synchronized (lifecycleLock) {
            if (closed || uuid == null || pointKey == null) {
                if (callback != null) {
                    notifyCallbacks(java.util.Collections.singletonList(callback), false);
                }
                return;
            }
            groupLocked(uuid).put(pointKey, time);
            long targetVersion = mutationVersion.incrementAndGet();
            dirty = true;
            if (callback != null) {
                List<Consumer<Boolean>> list = pendingCallbacks.get(Long.valueOf(targetVersion));
                if (list == null) {
                    list = new ArrayList<Consumer<Boolean>>();
                    pendingCallbacks.put(Long.valueOf(targetVersion), list);
                }
                list.add(callback);
            }
            scheduleSaveLocked();
        }
    }

    private void write(Map<UUID, Map<String, Long>> snapshot, File target, long writeVersion,
                       long snapshotMutationVersion) {
        boolean ok;
        List<Consumer<Boolean>> callbacks = null;
        synchronized (fileWriteLock) {
            if (writeVersion < writtenVersion || closed && writeVersion < writtenVersion) {
                // 已被更新快照（例如 close 最终快照）取代，旧 writer 必须无副作用退出。
                synchronized (lifecycleLock) {
                    pendingWriters = Math.max(0, pendingWriters - 1);
                }
                return;
            }
            if (closed) {
                // 关闭已经开始：禁止旧 writer 再写盘或触碰 dirty。
                synchronized (lifecycleLock) {
                    pendingWriters = Math.max(0, pendingWriters - 1);
                }
                return;
            }
            ok = writeFile(snapshot, target);
            synchronized (lifecycleLock) {
                pendingWriters = Math.max(0, pendingWriters - 1);
                if (ok) {
                    if (writeVersion > writtenVersion) {
                        writtenVersion = writeVersion;
                    }
                    lastWriteFailed = false;
                    if (mutationVersion.get() != snapshotMutationVersion) {
                        dirty = true;
                    }
                } else {
                    dirty = true;
                    lastWriteFailed = true;
                }
                callbacks = takeCallbacksLocked(ok ? snapshotMutationVersion : Long.MAX_VALUE);
                if (ok && dirty && !closed) {
                    scheduleSaveLocked();
                }
            }
        }
        notifyCallbacks(callbacks, ok);
    }

    private List<Consumer<Boolean>> takeCallbacksLocked(long upToVersion) {
        List<Consumer<Boolean>> result = new ArrayList<Consumer<Boolean>>();
        java.util.Iterator<Map.Entry<Long, List<Consumer<Boolean>>>> iterator =
                pendingCallbacks.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<Long, List<Consumer<Boolean>>> entry = iterator.next();
            if (entry.getKey().longValue() <= upToVersion) {
                result.addAll(entry.getValue());
                iterator.remove();
            }
        }
        return result;
    }

    private static void notifyCallbacks(List<Consumer<Boolean>> callbacks, boolean ok) {
        if (callbacks == null) {
            return;
        }
        for (Consumer<Boolean> callback : callbacks) {
            if (callback != null) {
                try {
                    callback.accept(Boolean.valueOf(ok));
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/YamlStorage.java:575", t);
                    // 回调异常不能影响存储状态
                }
            }
        }
    }

    int writeCountForTests() {
        return fileWrites.intValue();
    }

    private boolean writeFile(Map<UUID, Map<String, Long>> snapshot, File target) {
        try {
            fileWrites.incrementAndGet();
            YamlConfiguration configuration = new YamlConfiguration();
            configuration.set("players", new LinkedHashMap<String, Object>());
            for (Map.Entry<UUID, Map<String, Long>> entry : snapshot.entrySet()) {
                String base = "players." + entry.getKey().toString();
                for (Map.Entry<String, Long> record : entry.getValue().entrySet()) {
                    configuration.set(base + "." + encodeKey(record.getKey()), record.getValue());
                }
            }
            FileUtil.saveYaml(configuration, target);
            return true;
        } catch (Throwable exception) {
            logger.warning("保存 data.yml 失败: " + exception.getMessage());
            return false;
        }
    }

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

    static Map<String, Long> readRecords(ConfigurationSection section) {
        Map<String, Long> result = new LinkedHashMap<String, Long>();
        if (section != null) {
            collectRecords(section, "", result, 0);
        }
        return result;
    }

    private static void collectRecords(ConfigurationSection section, String prefix,
                                       Map<String, Long> result, int depth) {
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
    public void beginClaimAsync(final String operationId, final UUID owner, final String pointKey,
                                final long lootTime, final double cost,
                                final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.begin(operationId, owner, pointKey, lootTime, cost));
            }
        }, callback);
    }

    @Override
    public void markClaimWithdrawingAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimWithdrawingAsync(operationId, Double.NaN, callback);
    }

    @Override
    public void markClaimWithdrawingAsync(final String operationId, final double balanceBefore,
                                          final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markWithdrawing(operationId, balanceBefore));
            }
        }, callback);
    }

    @Override
    public void markClaimPaidAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimAsync(operationId, ClaimJournal.State.PAID, callback);
    }

    @Override
    public void markClaimAwardedAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimAsync(operationId, ClaimJournal.State.AWARDED, callback);
    }

    @Override
    public void markClaimRefundingAsync(final String operationId, final double balanceBeforeRefund,
                                        final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefunding(operationId, balanceBeforeRefund));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryingAsync(final String operationId, final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefundRetrying(operationId));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryingAsync(final String operationId, final int expectedAttempt,
                                              final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefundRetrying(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryFailedAsync(final String operationId, final int expectedAttempt,
                                                 final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefundRetryFailed(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryUnknownAsync(final String operationId, final int expectedAttempt,
                                                  final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefundRetryUnknown(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundedAsync(final String operationId, final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null
                        && claimJournal.markRefunded(operationId));
            }
        }, callback);
    }

    private void markClaimAsync(final String operationId, final ClaimJournal.State state,
                                final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null && claimJournal.mark(operationId, state));
            }
        }, callback);
    }

    @Override
    public void commitClaimAsync(final String operationId, final long lootTime,
                                 final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null && claimJournal.commit(operationId, lootTime));
            }
        }, callback);
    }

    @Override
    public void rollbackClaimAsync(final String operationId, final Consumer<Boolean> callback) {
        runJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal != null && claimJournal.rollback(operationId));
            }
        }, callback);
    }

    @Override
    public boolean beginClaimNow(final String operationId, final UUID owner, final String pointKey,
                                 final long lootTime, final double cost) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.begin(operationId, owner, pointKey, lootTime, cost);
    }

    @Override
    public boolean markClaimWithdrawingNow(final String operationId) {
        return markClaimWithdrawingNow(operationId, Double.NaN);
    }

    @Override
    public boolean markClaimWithdrawingNow(final String operationId, final double balanceBefore) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markWithdrawing(operationId, balanceBefore);
    }

    @Override
    public boolean markClaimPaidNow(final String operationId) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.mark(operationId, ClaimJournal.State.PAID);
    }

    @Override
    public boolean markClaimAwardedNow(final String operationId) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.mark(operationId, ClaimJournal.State.AWARDED);
    }

    @Override
    public boolean markClaimRefundingNow(final String operationId, final double balanceBeforeRefund) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefunding(operationId, balanceBeforeRefund);
    }

    @Override
    public boolean markClaimRefundRetryingNow(final String operationId) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefundRetrying(operationId);
    }

    @Override
    public boolean markClaimRefundRetryingNow(final String operationId, final int expectedAttempt) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefundRetrying(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundRetryFailedNow(final String operationId, final int expectedAttempt) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefundRetryFailed(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundRetryUnknownNow(final String operationId, final int expectedAttempt) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefundRetryUnknown(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundedNow(final String operationId) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.markRefunded(operationId);
    }

    @Override
    public boolean commitClaimNow(final String operationId, final long lootTime) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.commit(operationId, lootTime);
    }

    @Override
    public boolean rollbackClaimNow(final String operationId) {
        if (ServerThreads.isServerThread()) {
            return false;
        }
        return claimJournal != null && claimJournal.rollback(operationId);
    }

    @Override
    public java.util.List<ClaimJournal.ClaimRecord> pendingClaims() {
        if (ServerThreads.isServerThread() || claimJournal == null) {
            return java.util.Collections.<ClaimJournal.ClaimRecord>emptyList();
        }
        return claimJournal.pending();
    }

    private void runJournalTask(final java.util.concurrent.Callable<Boolean> task,
                                final Consumer<Boolean> callback) {
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    boolean ok;
                    try {
                        ok = Boolean.TRUE.equals(task.call());
                    } catch (Throwable failure) {
                        ok = false;
                    }
                    if (callback != null) {
                        try {
                            callback.accept(Boolean.valueOf(ok));
                        } catch (Throwable t) {
                            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/YamlStorage.java:765", t);
                            // 回调异常不影响 WAL 状态
                        }
                    }
                }
            });
        } catch (Throwable failure) {
            if (callback != null) {
                callback.accept(Boolean.FALSE);
            }
        }
    }

    @Override
    public String name() {
        return "YAML";
    }
}
