package com.xrsearch.search;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 搜刮点与虚拟点映射的内存索引。
 * <p>
 * 只负责并发容器和整体替换，不做 YAML/数据库 IO；持久化由 SearchPersistence 处理。
 * 整体替换引用而不是 clear 后逐条写入，保证网页/命令线程要么看到旧快照，
 * 要么看到新快照，不会看到清空到一半的中间状态。
 */
final class PointRepository {

    private volatile Map<String, SearchPoint> points =
            new ConcurrentHashMap<String, SearchPoint>();
    private volatile Map<String, String> virtualTables =
            new ConcurrentHashMap<String, String>();

    SearchPoint get(String key) {
        return key == null ? null : points.get(key);
    }

    SearchPoint put(String key, SearchPoint point) {
        return key == null || point == null ? null : points.put(key, point);
    }

    boolean remove(String key, SearchPoint expected) {
        return key != null && expected != null && points.remove(key, expected);
    }

    Collection<SearchPoint> values() {
        return new ArrayList<SearchPoint>(points.values());
    }

    int size() {
        return points.size();
    }

    boolean isEmpty() {
        return points.isEmpty();
    }

    void replaceAll(Map<String, SearchPoint> next) {
        points = next == null
                ? new ConcurrentHashMap<String, SearchPoint>()
                : new ConcurrentHashMap<String, SearchPoint>(next);
    }

    void clear() {
        points = new ConcurrentHashMap<String, SearchPoint>();
    }

    // ---- 虚拟点映射 ----

    String virtualGet(String key) {
        return key == null ? null : virtualTables.get(key);
    }

    String virtualPut(String key, String table) {
        return key == null || table == null ? null : virtualTables.put(key, table);
    }

    String virtualRemove(String key) {
        return key == null ? null : virtualTables.remove(key);
    }

    boolean virtualRemove(String key, String expected) {
        return key != null && expected != null && virtualTables.remove(key, expected);
    }

    Set<Map.Entry<String, String>> virtualEntrySet() {
        return virtualTables.entrySet();
    }

    Collection<String> virtualValues() {
        return new ArrayList<String>(virtualTables.values());
    }

    boolean virtualReplace(String key, String oldValue, String newValue) {
        return key != null && oldValue != null && newValue != null
                && virtualTables.replace(key, oldValue, newValue);
    }

    Map<String, String> virtualSnapshot() {
        return new LinkedHashMap<String, String>(virtualTables);
    }

    int virtualSize() {
        return virtualTables.size();
    }

    void virtualReplaceAll(Map<String, String> next) {
        virtualTables = next == null
                ? new ConcurrentHashMap<String, String>()
                : new ConcurrentHashMap<String, String>(next);
    }

    void virtualClear() {
        virtualTables = new ConcurrentHashMap<String, String>();
    }
}
