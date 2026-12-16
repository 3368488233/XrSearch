package com.xrsearch.web;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Web 编辑器 token 校验失败的限流与临时锁定（纯 Java、可注入时钟便于测试）。
 * <p>
 * 按客户端地址统计：在窗口期内连续失败达到上限后锁定一段时间；成功一次立即清零。
 * 所有状态只在内存中，进程重启即重置，不写任何文件。
 */
final class TokenAuthThrottle {

    static final int DEFAULT_MAX_FAILURES = 10;
    static final long DEFAULT_WINDOW_MS = 60_000L;
    static final long DEFAULT_LOCKOUT_MS = 300_000L;
    static final int DEFAULT_MAX_TRACKED = 4096;

    private static final class Entry {
        long windowStart;
        int failures;
        long lockedUntil;
        long lastSeen;
    }

    private final int maxFailures;
    private final long windowMillis;
    private final long lockoutMillis;
    private final int maxTracked;
    private final Map<String, Entry> entries = new HashMap<String, Entry>();

    TokenAuthThrottle() {
        this(DEFAULT_MAX_FAILURES, DEFAULT_WINDOW_MS, DEFAULT_LOCKOUT_MS, DEFAULT_MAX_TRACKED);
    }

    TokenAuthThrottle(int maxFailures, long windowMillis, long lockoutMillis, int maxTracked) {
        this.maxFailures = Math.max(1, maxFailures);
        this.windowMillis = Math.max(1L, windowMillis);
        this.lockoutMillis = Math.max(1L, lockoutMillis);
        this.maxTracked = Math.max(1, maxTracked);
    }

    /** 当前是否处于锁定期；返回剩余锁定毫秒数，未锁定返回 0。 */
    synchronized long retryAfterMillis(String key, long now) {
        if (key == null) {
            return 0L;
        }
        Entry entry = entries.get(key);
        if (entry == null) {
            return 0L;
        }
        if (entry.lockedUntil > now) {
            return entry.lockedUntil - now;
        }
        if (entry.lockedUntil > 0L && entry.lockedUntil <= now) {
            entries.remove(key);
            return 0L;
        }
        if (now - entry.windowStart > windowMillis) {
            entries.remove(key);
        }
        return 0L;
    }

    /** 记录一次校验失败；达到阈值立即进入临时锁定。 */
    synchronized void recordFailure(String key, long now) {
        if (key == null) {
            return;
        }
        Entry entry = entries.get(key);
        if (entry == null) {
            evictIfNeeded(key, now);
            entry = new Entry();
            entry.windowStart = now;
            entries.put(key, entry);
        } else if (entry.lockedUntil > 0L && entry.lockedUntil <= now) {
            entry.lockedUntil = 0L;
            entry.failures = 0;
            entry.windowStart = now;
        } else if (now - entry.windowStart > windowMillis) {
            entry.windowStart = now;
            entry.failures = 0;
        }
        entry.lastSeen = now;
        entry.failures++;
        if (entry.failures >= maxFailures) {
            entry.lockedUntil = now + lockoutMillis;
            entry.failures = 0;
            entry.windowStart = now;
        }
    }

    /** 校验成功：清除该地址的失败计数与锁定。 */
    synchronized void recordSuccess(String key) {
        if (key != null) {
            entries.remove(key);
        }
    }

    /** 当前窗口内失败次数（测试/诊断用）。 */
    synchronized int failureCount(String key, long now) {
        Entry entry = key == null ? null : entries.get(key);
        if (entry == null || entry.lockedUntil > now) {
            return 0;
        }
        if (now - entry.windowStart > windowMillis) {
            return 0;
        }
        return entry.failures;
    }

    synchronized int trackedSize() {
        return entries.size();
    }

    private void evictIfNeeded(String keepKey, long now) {
        if (entries.size() < maxTracked) {
            return;
        }
        // 先清掉窗口过期且未锁定的记录，避免大量伪造来源地址把内存撑大。
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Entry entry = iterator.next().getValue();
            boolean expired = now - entry.windowStart > windowMillis;
            boolean unlocked = entry.lockedUntil <= now;
            if (expired && unlocked) {
                iterator.remove();
            }
        }
        // 极端情况下仍满：淘汰最早活跃的一条（除当前地址外）。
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
