package com.xrsearch.hook;

import com.xrsearch.XrSearch;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;

import java.lang.reflect.Method;
import java.util.Locale;

/**
 * ItemsAdder 自定义方块挂钩。
 * <p>
 * 通过反射调用 CustomBlock.byAlreadyPlaced(Block)，不硬依赖 ItemsAdder。
 * 支持在 config.yml 的 hooks.itemsadder-auto-link 中按自定义方块 ID 绑定战利品表。
 */
public final class ItemsAdderHook {

    private static XrSearch plugin;
    private static volatile boolean enabled;
    private static boolean attempted;
    private static boolean warnedFailure;
    private static long lastAttemptAt;
    private static Method byAlreadyPlaced;
    private static Method getNamespacedId;

    private ItemsAdderHook() {
    }

    public static void init(XrSearch owner) {
        plugin = owner;
        enabled = false;
        attempted = false;
        warnedFailure = false;
        lastAttemptAt = 0L;
        byAlreadyPlaced = null;
        getNamespacedId = null;
        tryInit();
    }

    /**
     * ItemsAdder 可能晚于 XrSearch 加载；第一次识别自定义方块时按需重试，
     * 避免服务器启动顺序导致自动绑定永久失效。
     */
    private static boolean tryInit() {
        if (enabled) {
            return true;
        }
        if (plugin == null || !plugin.getSettings().itemsAdderHook) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (attempted && now - lastAttemptAt < 5000L) {
            return false;
        }
        attempted = true;
        lastAttemptAt = now;
        if (Bukkit.getPluginManager().getPlugin("ItemsAdder") == null) {
            return false;
        }
        try {
            Class<?> customBlock = Class.forName("dev.lone.itemsadder.api.CustomBlock");
            byAlreadyPlaced = customBlock.getMethod("byAlreadyPlaced", Block.class);
            getNamespacedId = customBlock.getMethod("getNamespacedID");
            enabled = true;
            plugin.getLogger().info("已挂钩 ItemsAdder，自定义方块可作为搜刮点。");
            return true;
        } catch (Throwable exception) {
            if (!warnedFailure) {
                warnedFailure = true;
                plugin.getLogger().warning("ItemsAdder 挂钩失败（不影响其它功能）: " + exception.getMessage());
            }
            return false;
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** 返回自定义方块 ID，不是自定义方块返回 null */
    public static String getCustomBlockId(Block block) {
        if (block == null) {
            return null;
        }
        if (!enabled && !tryInit()) {
            return null;
        }
        try {
            Object custom = byAlreadyPlaced.invoke(null, block);
            if (custom == null) {
                return null;
            }
            Object id = getNamespacedId.invoke(custom);
            return id == null ? null : String.valueOf(id);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/ItemsAdderHook.java:95", t);
            return null;
        }
    }

    public static boolean isCustomBlock(Block block) {
        return getCustomBlockId(block) != null;
    }

    /** 按 AutoLink 配置查表名，支持带/不带 itemsadder: 前缀 */
    public static String tableFor(Block block) {
        if (plugin == null || plugin.getSettings().itemsAdderAutoLink.isEmpty()) {
            return null;
        }
        String id = getCustomBlockId(block);
        if (id == null) {
            return null;
        }
        String key = id.toLowerCase(Locale.ROOT);
        String table = plugin.getSettings().itemsAdderAutoLink.get(key);
        if (table == null) {
            table = plugin.getSettings().itemsAdderAutoLink.get("itemsadder:" + key);
        }
        if (table == null && key.startsWith("itemsadder:")) {
            table = plugin.getSettings().itemsAdderAutoLink.get(key.substring("itemsadder:".length()));
        }
        return table;
    }
}
