package com.xrsearch.hook;

import com.xrsearch.XrSearch;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;

/**
 * PlaceholderAPI 挂钩。
 * <p>
 * 用于在物品名称、Lore、条件里解析 %变量%。
 * 没有安装 PlaceholderAPI 时原样返回，不会报错。
 */
public final class PlaceholderHook {

    private static volatile Method setPlaceholders;
    private static volatile boolean initialized = false;
    private static boolean attempted = false;
    private static long lastAttemptAt = 0L;

    private PlaceholderHook() {
    }

    /** 插件启动时调用 */
    public static void init() {
        initialized = true;
        attempted = false;
        lastAttemptAt = 0L;
        setPlaceholders = null;
        tryInit();
    }

    /** PlaceholderAPI 可能晚加载，按需重试；失败后 5 秒内不重复反射。 */
    private static void tryInit() {
        if (setPlaceholders != null) {
            return;
        }
        XrSearch plugin = XrSearch.getInstance();
        if (plugin != null && plugin.getSettings() != null && !plugin.getSettings().placeholderEnabled) {
            return;
        }
        if (attempted && System.currentTimeMillis() - lastAttemptAt < 5000L) {
            return;
        }
        attempted = true;
        lastAttemptAt = System.currentTimeMillis();
        try {
            Class<?> api = Class.forName("me.clip.placeholderapi.PlaceholderAPI");
            setPlaceholders = api.getMethod("setPlaceholders", Player.class, String.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/PlaceholderHook.java:50", t);
            setPlaceholders = null;
        }
    }

    /** 是否可用 */
    public static boolean isEnabled() {
        return setPlaceholders != null;
    }

    /** 解析占位符 */
    public static String apply(Player player, String text) {
        if (text == null) {
            return "";
        }
        if (!initialized) {
            init();
        }
        if (setPlaceholders == null) {
            tryInit();
        }
        if (setPlaceholders == null || player == null) {
            return text;
        }
        try {
            Object value = setPlaceholders.invoke(null, player, text);
            return value == null ? text : String.valueOf(value);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/PlaceholderHook.java:77", t);
            return text;
        }
    }
}
