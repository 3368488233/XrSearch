package com.xrsearch.util;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 把配置里的颜色名或染色玻璃材质名归一化成可用的玻璃材质。
 * <p>
 * 格内百分比使用物品堆叠数显示，底色直接使用染色玻璃块或玻璃板；这样不依赖资源包，
 * 也不会出现地图物品在物品栏里只显示默认纹理的问题。
 */
public final class ProgressColor {

    private static final Map<String, String> GLASS = new HashMap<String, String>();

    static {
        put("WHITE");
        put("ORANGE");
        put("MAGENTA");
        put("LIGHT_BLUE");
        put("YELLOW");
        put("LIME");
        put("PINK");
        put("GRAY");
        put("LIGHT_GRAY");
        put("CYAN");
        put("PURPLE");
        put("BLUE");
        put("BROWN");
        put("GREEN");
        put("RED");
        put("BLACK");
        // 不是原版玻璃颜色，但常见于配置；映射到最接近的原版颜色。
        GLASS.put("PALE_BLUE", "LIGHT_BLUE");
        GLASS.put("DARK_GREEN", "GREEN");
        GLASS.put("DARK_GRAY", "GRAY");
    }

    private ProgressColor() {
    }

    private static void put(String color) {
        GLASS.put(color, color);
    }

    /**
     * 统一颜色名：接受 GRAY、LIGHT_BLUE_STAINED_GLASS_PANE、LIGHT_BLUE_GLASS 等写法。
     */
    public static String normalize(String raw) {
        if (raw == null) {
            return "GRAY";
        }
        String value = raw.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        String[] suffixes = {
                "_STAINED_GLASS_PANE", "_STAINED_GLASS", "_GLASS_PANE", "_GLASS",
                "_CONCRETE_POWDER", "_CONCRETE", "_TERRACOTTA", "_WOOL", "_CARPET"
        };
        for (String suffix : suffixes) {
            if (value.endsWith(suffix)) {
                value = value.substring(0, value.length() - suffix.length());
                break;
            }
        }
        return GLASS.containsKey(value) ? value : "GRAY";
    }

    /** 返回可用于 MaterialCompat 的玻璃材质名；AUTO 时按配置后缀决定板/块。 */
    public static String glassMaterial(String raw) {
        return glassMaterial(raw, "AUTO");
    }

    /**
     * 返回指定形态的玻璃材质名。
     * <p>
     * shape 支持 PANE / BLOCK / AUTO：
     * PANE 强制玻璃板，BLOCK 强制玻璃块，AUTO 沿用配置里是否写了 _STAINED_GLASS。
     * 形状只影响玻璃；颜色仍由 raw 归一化得到。
     */
    public static String glassMaterial(String raw, String shape) {
        String color = normalize(raw);
        String mapped = GLASS.get(color);
        if (mapped == null) {
            mapped = "GRAY";
        }
        String upperShape = shape == null ? "AUTO"
                : shape.trim().toUpperCase(Locale.ROOT);
        boolean block;
        if ("BLOCK".equals(upperShape)) {
            block = true;
        } else if ("PANE".equals(upperShape)) {
            block = false;
        } else {
            String upper = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT)
                    .replace('-', '_').replace(' ', '_');
            block = upper.endsWith("_STAINED_GLASS")
                    && !upper.endsWith("_STAINED_GLASS_PANE");
        }
        return mapped + (block ? "_STAINED_GLASS" : "_STAINED_GLASS_PANE");
    }

    /** 颜色是否可识别；用于配置加载提示。 */
    public static boolean isKnown(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return false;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        for (String suffix : new String[]{
                "_STAINED_GLASS_PANE", "_STAINED_GLASS", "_GLASS_PANE", "_GLASS"}) {
            if (value.endsWith(suffix)) {
                value = value.substring(0, value.length() - suffix.length());
                break;
            }
        }
        return GLASS.containsKey(value);
    }
}
