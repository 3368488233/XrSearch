package com.xrsearch.search;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 存储写入失败时的内存冷却兜底。
 * <p>
 * 按点位分组保存“玩家 -> 最近一次写入时间”，避免每次冷却读写都拼接
 * {@code uuid|pointKey} 字符串；删除点位时按分组 O(1) 清理，不需要扫描全表。
 * 分组增删共用一把专用锁，容量计数只用于上限判断，允许极端并发下少量误差。
 */
final class FallbackCooldownStore {

    static final int MAX_ENTRIES = 50000;

    private final Map<String, Map<UUID, Long>> valuesByPoint =
            new ConcurrentHashMap<String, Map<UUID, Long>>();
    private final Object lock = new Object();
    private final AtomicInteger entryCount = new AtomicInteger();
    private volatile boolean limitWarned = false;

    /** 取某个玩家/点位的兜底时间；没有时返回 null。 */
    Long get(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null) {
            return null;
        }
        Map<UUID, Long> values = valuesByPoint.get(pointKey);
        return values == null ? null : values.get(uuid);
    }

    /**
     * 写入兜底时间；达到上限且该玩家/点位没有旧记录时返回 false。
     */
    boolean put(UUID uuid, String pointKey, long time) {
        if (uuid == null || pointKey == null) {
            return false;
        }
        synchronized (lock) {
            Map<UUID, Long> values = valuesByPoint.get(pointKey);
            if (values == null) {
                if (entryCount.get() >= MAX_ENTRIES) {
                    return false;
                }
                values = new ConcurrentHashMap<UUID, Long>();
                valuesByPoint.put(pointKey, values);
            }
            Long previous = values.get(uuid);
            if (previous == null && entryCount.get() >= MAX_ENTRIES) {
                if (values.isEmpty()) {
                    valuesByPoint.remove(pointKey, values);
                }
                return false;
            }
            values.put(uuid, time);
            if (previous == null) {
                entryCount.incrementAndGet();
            }
            return true;
        }
    }

    /** 移除一个玩家/点位的兜底；没有记录时不改变计数。 */
    void remove(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null) {
            return;
        }
        synchronized (lock) {
            Map<UUID, Long> values = valuesByPoint.get(pointKey);
            if (values == null) {
                return;
            }
            if (values.remove(uuid) != null) {
                decrement(1);
            }
            if (values.isEmpty()) {
                valuesByPoint.remove(pointKey, values);
            }
        }
    }

    /** 删除一个点位的全部分组，并同步调整容量计数。 */
    void removePoint(String pointKey) {
        if (pointKey == null) {
            return;
        }
        synchronized (lock) {
            Map<UUID, Long> values = valuesByPoint.remove(pointKey);
            if (values == null) {
                return;
            }
            int removed = values.size();
            values.clear();
            decrement(removed);
        }
    }

    /** 批量删除多个点位；先判空，避免每次解绑都分配迭代器。 */
    void removePoints(Set<String> pointKeys) {
        if (pointKeys == null || pointKeys.isEmpty() || valuesByPoint.isEmpty()) {
            return;
        }
        for (String pointKey : pointKeys) {
            removePoint(pointKey);
        }
    }

    /** 只保留仍然存在的点位/虚拟键，防止长期运行积累不可达冷却。 */
    void retainOnly(Set<String> loadedPoints, Set<String> loadedVirtual) {
        if (valuesByPoint.isEmpty()) {
            return;
        }
        synchronized (lock) {
            List<String> removedKeys = new ArrayList<String>();
            for (String key : valuesByPoint.keySet()) {
                if ((loadedPoints != null && loadedPoints.contains(key))
                        || (loadedVirtual != null && loadedVirtual.contains(key))) {
                    continue;
                }
                removedKeys.add(key);
            }
            for (String key : removedKeys) {
                Map<UUID, Long> values = valuesByPoint.remove(key);
                if (values != null) {
                    int removed = values.size();
                    values.clear();
                    decrement(removed);
                }
            }
        }
    }

    /** 清空全部兜底；重载/关服/全表重置时调用。 */
    void clear() {
        synchronized (lock) {
            valuesByPoint.clear();
            entryCount.set(0);
        }
    }

    boolean isEmpty() {
        return valuesByPoint.isEmpty();
    }

    int size() {
        return entryCount.get();
    }

    /** 第一次达到上限时返回 true，由调用方记录一次警告。 */
    boolean markLimitWarned() {
        if (limitWarned) {
            return false;
        }
        synchronized (lock) {
            if (limitWarned) {
                return false;
            }
            limitWarned = true;
            return true;
        }
    }

    void resetLimitWarning() {
        limitWarned = false;
    }

    private void decrement(int amount) {
        if (amount <= 0) {
            return;
        }
        int remaining = entryCount.addAndGet(-amount);
        if (remaining < 0) {
            entryCount.set(0);
        }
    }
}
