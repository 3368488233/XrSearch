package com.xrsearch.compat;

import org.bukkit.Bukkit;

/**
 * 服务器线程识别。
 * <p>
 * 主线程/区域线程上禁止执行 JDBC 与阻塞文件 IO。测试环境使用 FakeBukkit 时
 * Bukkit.isPrimaryThread() 恒为 true，因此提供显式标记，让回归测试能模拟真实
 * CraftBukkit/Folia 线程；真实服务端通过 CraftBukkit 类名判定，避免误伤纯 JVM 测试。
 */
public final class ServerThreads {

    private static final ThreadLocal<Boolean> MARKED_SERVER = new ThreadLocal<Boolean>();

    private ServerThreads() {
    }

    public static boolean isServerThread() {
        Boolean marked = MARKED_SERVER.get();
        if (marked != null) {
            return marked.booleanValue();
        }
        try {
            if (Bukkit.getServer() != null && Bukkit.isPrimaryThread()) {
                String name = Bukkit.getServer().getClass().getName();
                if (name.startsWith("org.bukkit.craftbukkit") || name.startsWith("io.papermc")) {
                    return true;
                }
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/ServerThreads.java:31", t);
            // 纯 JVM 测试
        }
        String name = Thread.currentThread().getName();
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("server thread") || lower.contains("region") || lower.contains("folia");
    }

    /** 测试/线程投递辅助：标记当前线程为服务器线程，返回旧状态供恢复。 */
    public static Boolean markServerThread(boolean server) {
        Boolean previous = MARKED_SERVER.get();
        MARKED_SERVER.set(Boolean.valueOf(server));
        return previous;
    }

    public static void restore(Boolean previous) {
        if (previous == null) {
            MARKED_SERVER.remove();
        } else {
            MARKED_SERVER.set(previous);
        }
    }

    /** 断言当前线程不是服务器线程；否则抛出明确异常，防止主线程 JDBC/文件 IO。 */
    public static void requireOffServerThread(String action) {
        if (isServerThread()) {
            throw new IllegalStateException(action + " 禁止在服务器主线程/区域线程执行");
        }
    }
}
