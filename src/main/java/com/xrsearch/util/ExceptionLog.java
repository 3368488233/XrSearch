package com.xrsearch.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 吞异常点的限流告警：保留原有容错行为，同时以一分钟窗口记录一次上下文，避免刷屏。
 */
public final class ExceptionLog {
    private static final long WINDOW_MS = 60_000L;
    private static final Logger LOG = Logger.getLogger("XrSearch");
    private static final ConcurrentHashMap<String, Long> LAST_SEEN = new ConcurrentHashMap<>();

    private ExceptionLog() {
    }

    /** 以站点标识限流记录一次被捕获的 Throwable。 */
    public static void warn(String site, Throwable t) {
        long now = System.currentTimeMillis();
        Long last = LAST_SEEN.get(site);
        if (last != null && now - last < WINDOW_MS) {
            return;
        }
        LAST_SEEN.put(site, now);
        String detail = t.getClass().getName() + ": " + String.valueOf(t.getMessage());
        LOG.log(Level.WARNING, "[" + site + "] 捕获异常（已按行为要求忽略）: " + detail, t);
    }
}
