package com.xrsearch.web;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 网页编辑器 /api/reload 的按 IP 速率限制（纯 Java、可注入时钟便于测试）。
 * <p>
 * 固定窗口计数：同一客户端地址在 60 秒内最多 6 次重载请求；
 * 超出后返回剩余等待毫秒数，由 HTTP 层响应 429 + Retry-After。
 * 状态只在内存中，进程重启即重置，不写任何文件。
 */
final class ReloadThrottle {

    static final int DEFAULT_MAX_REQUESTS = 6;
    static final long DEFAULT_WINDOW_MS = 60_000L;
    static final int DEFAULT_MAX_TRACKED = 4096;

    private static final class Entry {
        long windowStart;
        int count;
        long lastSeen;
    }

    private final int maxRequests;
    private final long windowMillis;
    private final int maxTracked;
    private final Map<String, Entry> entries = new HashMap<String, Entry>();

    ReloadThrottle() {
        this(DEFAULT_MAX_REQUESTS, DEFAULT_WINDOW_MS, DEFAULT_MAX_TRACKED);
    }

    ReloadThrottle(int maxRequests, long windowMillis, int maxTracked) {
        this.maxRequests = Math.max(1, maxRequests);
        this.windowMillis = Math.max(1L, windowMillis);
        this.maxTracked = Math.max(1, maxTracked);
    }

    /**
     * 尝试消费一次重载配额。
     *
     * @return 0 表示允许本次重载并已计数；大于 0 表示已被限流，值为建议的 Retry-After 毫秒数
     */
    synchronized long tryAcquire(String key, long now) {
        if (key == null) {
            return 0L;
        }
        Entry entry = entries.get(key);
        if (entry == null) {
            evictIfNeeded(key, now);
            entry = new Entry();
            entry.windowStart = now;
            entries.put(key, entry);
        } else if (now - entry.windowStart >= windowMillis) {
            entry.windowStart = now;
            entry.count = 0;
        }
        entry.lastSeen = now;
        if (entry.count >= maxRequests) {
            return Math.max(1L, entry.windowStart + windowMillis - now);
        }
        entry.count++;
        return 0L;
    }

    synchronized int trackedSize() {
        return entries.size();
    }

    private void evictIfNeeded(String keepKey, long now) {
        if (entries.size() < maxTracked) {
            return;
        }
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            if (now - entry.windowStart >= windowMillis) {
                iterator.remove();
            }
        }
        while (entries.size() >= maxTracked) {
            String oldestKey = null;
            long oldestSeen = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                if (keepKey != null && keepKey.equals(item.getKey())) {
                    continue;
                }
                if (item.getValue().lastSeen < oldestSeen) {
                    oldestSeen = item.getValue().lastSeen;
                    oldestKey = item.getKey();
                }
            }
            if (oldestKey == null) {
                return;
            }
            entries.remove(oldestKey);
        }
    }
}
