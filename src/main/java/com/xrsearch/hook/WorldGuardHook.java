package com.xrsearch.hook;

import com.xrsearch.XrSearch;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;

/**
 * WorldGuard 领地保护软挂钩。
 * <p>
 * 不硬依赖 WorldGuard：安装后调用 WorldGuardPlugin#canBuild(Player, Block)，
 * 判断玩家在当前领地是否有建造/交互权限；未安装时一律放行。
 */
public final class WorldGuardHook {

    private static XrSearch plugin;
    /** 是否安装了 WorldGuard 且开启了挂钩；安装但反射失败时也必须拒绝，不能放行。 */
    private static boolean active;
    private static volatile boolean enabled;
    private static boolean warnedFailure;
    private static boolean attempted;
    private static long lastAttemptAt;
    private static Object worldGuardPlugin;
    private static Method canBuild;
    private static Method canBuildLocation;

    private WorldGuardHook() {
    }

    public static void init(XrSearch owner) {
        plugin = owner;
        active = false;
        enabled = false;
        warnedFailure = false;
        attempted = false;
        lastAttemptAt = 0L;
        worldGuardPlugin = null;
        canBuild = null;
        canBuildLocation = null;
        tryInit();
    }

    /**
     * 尝试挂钩 WorldGuard。
     * WorldGuard 可能在 XrSearch 之后加载，因此不能只探测一次。
     * 只有确认插件存在后才把 active 置为 true；挂钩失败时保持 active=true 并失败关闭，
     * 不允许因为反射异常而悄悄放行领地保护。
     */
    private static boolean tryInit() {
        if (enabled) {
            return true;
        }
        if (plugin == null || !plugin.getSettings().worldGuardHook) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (attempted && now - lastAttemptAt < 5000L) {
            return active && enabled;
        }
        attempted = true;
        lastAttemptAt = now;
        // 先做 5 秒节流，再查插件表：未安装 WorldGuard 的服每次破坏方块/右键
        // 都会走这里，不能每次都调用 PluginManager。
        if (Bukkit.getPluginManager().getPlugin("WorldGuard") == null) {
            active = false;
            return false;
        }
        active = true;
        try {
            Class<?> pluginClass = Class.forName("com.sk89q.worldguard.bukkit.WorldGuardPlugin");
            worldGuardPlugin = pluginClass.getMethod("inst").invoke(null);
            try {
                canBuild = pluginClass.getMethod("canBuild", Player.class, Block.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/WorldGuardHook.java:76", t);
                // WorldGuard 7 的某些构建只暴露 Location 重载
                canBuild = null;
            }
            try {
                canBuildLocation = pluginClass.getMethod("canBuild", Player.class, org.bukkit.Location.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/WorldGuardHook.java:82", t);
                canBuildLocation = null;
            }
            if (canBuild == null && canBuildLocation == null) {
                throw new NoSuchMethodException("canBuild(Player, Block/Location)");
            }
            enabled = true;
            plugin.getLogger().info("已挂钩 WorldGuard，搜刮点会检查领地建造权限。");
            return true;
        } catch (Throwable exception) {
            if (!warnedFailure) {
                warnedFailure = true;
                plugin.getLogger().warning("WorldGuard 挂钩失败（不影响其它功能）: " + exception.getMessage());
            }
            return false;
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** 玩家是否可以在该方块处搜刮；未安装/未开启 WorldGuard 时返回 true */
    public static boolean canBuild(Player player, Block block) {
        if (player == null || block == null) {
            return true;
        }
        if (!active && !tryInit()) {
            return true;
        }
        if (!enabled) {
            // WorldGuard 已安装但挂钩失败：失败关闭，避免玩家借异常绕过领地保护。
            if (!warnedFailure && plugin != null) {
                warnedFailure = true;
                plugin.getLogger().warning("WorldGuard 挂钩不可用，已拒绝领地搜刮；请检查版本兼容性。");
            }
            return false;
        }
        try {
            Object value = canBuild != null
                    ? canBuild.invoke(worldGuardPlugin, player, block)
                    : canBuildLocation.invoke(worldGuardPlugin, player, block.getLocation());
            // 挂钩已启用时必须拿到明确的布尔结果；异常/未知返回值一律拒绝，避免保护失效。
            return value instanceof Boolean && (Boolean) value;
        } catch (Throwable exception) {
            if (plugin != null && plugin.getSettings().debug) {
                plugin.getLogger().warning("WorldGuard 权限检查失败，已拒绝: " + exception.getMessage());
            }
            return false;
        }
    }
}
