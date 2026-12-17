package com.xrsearch.util;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.Locale;

/**
 * 文本工具类。
 * <p>
 * 负责颜色代码转换（含 1.16+ 的十六进制颜色）、时间格式化、进度条绘制。
 * 所有方法都做了空值保护，避免配置写错导致插件报错。
 */
public final class Text {

    /** 十六进制颜色表达式：&#RRGGBB */
    private static final Pattern HEX_PATTERN = Pattern.compile("&#([A-Fa-f0-9]{6})");

    /** 当前服务端是否支持十六进制颜色（1.16 及以上） */
    private static final boolean HEX_SUPPORTED = detectHexSupport();

    /**
     * 带颜色文本的小容量缓存。
     * GUI 标题、进度条括号、按钮 Lore 等短文本会在每次开箱/刷新时重复转换；
     * 只缓存包含颜色代码且长度不超过 128 的字符串，最多 512 条，避免无界增长。
     */
    private static final int COLOR_CACHE_LIMIT = 512;
    private static final Map<String, String> COLOR_CACHE =
            new ConcurrentHashMap<String, String>();

    private Text() {
    }

    /**
     * 判断服务端是否支持 RGB 颜色。
     * 1.16 起聊天组件才支持 #RRGGBB，低版本只能用 16 种基础色。
     */
    private static boolean detectHexSupport() {
        try {
            String version = Bukkit.getBukkitVersion(); // 例如 1.16.5-R0.1-SNAPSHOT
            String[] parts = version.split("-")[0].split("\\.");
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 1 || (major == 1 && minor >= 16);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/Text.java:52", t);
            return false;
        }
    }

    /**
     * 转换颜色代码。
     * 支持 &a 这种传统写法，也支持 &#FF5500 这种十六进制写法。
     * 低版本服务端会自动把十六进制颜色转换成最接近的传统颜色。
     */
    public static String color(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        // 快速路径：没有 & 就不可能有颜色代码，直接返回，省掉正则与 StringBuilder。
        // 物品名、控制台统计等绝大多数文本都走这里。
        if (input.indexOf('&') < 0) {
            return input;
        }
        // 短颜色文本通常是固定文案；缓存命中时只做一次哈希查找，避免重复正则/扫描。
        boolean cacheable = input.length() <= 128;
        if (cacheable) {
            String cached = COLOR_CACHE.get(input);
            if (cached != null) {
                return cached;
            }
        }
        String result = input;
        if (HEX_SUPPORTED) {
            Matcher matcher = HEX_PATTERN.matcher(result);
            StringBuffer buffer = new StringBuffer();
            while (matcher.find()) {
                String hex = matcher.group(1);
                StringBuilder replacement = new StringBuilder("§x");
                for (char c : hex.toCharArray()) {
                    replacement.append('§').append(Character.toLowerCase(c));
                }
                matcher.appendReplacement(buffer, Matcher.quoteReplacement(replacement.toString()));
            }
            matcher.appendTail(buffer);
            result = buffer.toString();
        } else {
            Matcher matcher = HEX_PATTERN.matcher(result);
            StringBuffer buffer = new StringBuffer();
            while (matcher.find()) {
                matcher.appendReplacement(buffer, Matcher.quoteReplacement(nearestLegacyColor(matcher.group(1))));
            }
            matcher.appendTail(buffer);
            result = buffer.toString();
        }
        result = ChatColor.translateAlternateColorCodes('&', result);
        if (cacheable && COLOR_CACHE.size() < COLOR_CACHE_LIMIT) {
            // 并发下另一个线程可能已经放入同一键；返回实际缓存值，保持所有调用方结果一致。
            String existing = COLOR_CACHE.putIfAbsent(input, result);
            if (existing != null) {
                return existing;
            }
        }
        return result;
    }

    /** 批量转换颜色 */
    public static List<String> color(List<String> input) {
        List<String> result = new ArrayList<String>();
        if (input == null) {
            return result;
        }
        for (String line : input) {
            result.add(color(line));
        }
        return result;
    }

    /**
     * 判断一段“已上色”文本去掉 § 颜色代码后是否为空。
     * 比 strip(input).isEmpty() 少一次字符串复制，用于每条消息发送前的空消息判断。
     */
    public static boolean isBlankColored(String input) {
        if (input == null) {
            return true;
        }
        int length = input.length();
        for (int i = 0; i < length; i++) {
            char c = input.charAt(i);
            if (c == '\u00A7') {
                i++;
                continue;
            }
            if (!Character.isWhitespace(c)) {
                return false;
            }
        }
        return true;
    }

    /** 去掉所有颜色代码 */
    public static String strip(String input) {
        if (input == null) {
            return "";
        }
        return ChatColor.stripColor(color(input));
    }

    /**
     * 把 #RRGGBB 转成最接近的 16 种传统颜色之一。
     * 用于 1.16 以下的服务端降级显示。
     */
    private static String nearestLegacyColor(String hex) {
        int r = Integer.parseInt(hex.substring(0, 2), 16);
        int g = Integer.parseInt(hex.substring(2, 4), 16);
        int b = Integer.parseInt(hex.substring(4, 6), 16);

        int[][] palette = {
                {0, 0, 0}, {0, 0, 170}, {0, 170, 0}, {0, 170, 170},
                {170, 0, 0}, {170, 0, 170}, {255, 170, 0}, {170, 170, 170},
                {85, 85, 85}, {85, 85, 255}, {85, 255, 85}, {85, 255, 255},
                {255, 85, 85}, {255, 85, 255}, {255, 255, 85}, {255, 255, 255}
        };
        char[] codes = {'0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'};

        int best = 0;
        long bestDistance = Long.MAX_VALUE;
        for (int i = 0; i < palette.length; i++) {
            long dr = r - palette[i][0];
            long dg = g - palette[i][1];
            long db = b - palette[i][2];
            long distance = dr * dr + dg * dg + db * db;
            if (distance < bestDistance) {
                bestDistance = distance;
                best = i;
            }
        }
        return "§" + codes[best];
    }

    /**
     * 格式化时长。
     * 例：3725000 毫秒 -> "1小时2分5秒"
     */
    public static String formatTime(long millis) {
        if (millis < 0 || millis >= 315360000000L) {
            // 负数与超过 10 年的哨兵值显示为“永久”；0 表示不冷却
            return "永久";
        }
        if (millis == 0L) {
            return "0秒";
        }
        long totalSeconds = millis / 1000L;
        long days = totalSeconds / 86400L;
        long hours = (totalSeconds % 86400L) / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;

        StringBuilder builder = new StringBuilder();
        // 每一档都保留非零值，避免“1 小时 2 分 5 秒”被截成“1 小时 2 分”。
        // 玩家看到的冷却时间必须和实际剩余时间一致，不能因为显示省略造成误解。
        if (days > 0) {
            builder.append(days).append("天");
        }
        if (hours > 0) {
            builder.append(hours).append("小时");
        }
        if (minutes > 0) {
            builder.append(minutes).append("分");
        }
        if (seconds > 0) {
            builder.append(seconds).append("秒");
        }
        if (builder.length() == 0) {
            return "0秒";
        }
        return builder.toString();
    }

    /** 绘制进度条，返回已上色的字符串 */
    public static String bar(double progress, int length, String symbol, String filledColor, String emptyColor) {
        return barColored(progress, length, symbol, color(filledColor), color(emptyColor));
    }

    /**
     * 已上色片段的进度条：调用方传入的 filledColor/emptyColor 必须已经过 {@link #color(String)}。
     * 供每次刷新都要重绘的界面复用预转换颜色，避免重复正则与字符串分配。
     */
    public static String barColored(double progress, int length, String symbol,
                                    String filledColor, String emptyColor) {
        if (length < 1) {
            length = 1;
        }
        String actualSymbol = symbol == null ? "" : symbol;
        String actualFilled = filledColor == null ? "" : filledColor;
        String actualEmpty = emptyColor == null ? "" : emptyColor;
        double clamped = Math.max(0.0D, Math.min(1.0D, progress));
        int filled = (int) Math.round(clamped * length);
        StringBuilder builder = new StringBuilder(length * Math.max(1, actualSymbol.length()) + 8);
        builder.append(actualFilled);
        for (int i = 0; i < filled; i++) {
            builder.append(actualSymbol);
        }
        builder.append(actualEmpty);
        for (int i = filled; i < length; i++) {
            builder.append(actualSymbol);
        }
        return builder.toString();
    }

    /** 把 0.0-1.0 转成整数百分比 */
    public static int percent(double progress) {
        return (int) Math.round(Math.max(0.0D, Math.min(1.0D, progress)) * 100.0D);
    }

    /** 安全地把字符串转成整数 */
    public static int parseInt(String input, int defaultValue) {
        if (input == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(input.trim());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/Text.java:269", t);
            return defaultValue;
        }
    }

    /** 安全地把字符串转成小数 */
    public static double parseDouble(String input, double defaultValue) {
        if (input == null) {
            return defaultValue;
        }
        try {
            double value = Double.parseDouble(input.trim());
            // NaN/Infinity 会让后续 (long) 强转和金额比较出现不可预测结果，统一按非法值处理。
            return Double.isNaN(value) || Double.isInfinite(value) ? defaultValue : value;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/Text.java:283", t);
            return defaultValue;
        }
    }

    /** 安全地把字符串转成长整数 */
    public static long parseLong(String input, long defaultValue) {
        if (input == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(input.trim());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/Text.java:295", t);
            return defaultValue;
        }
    }

    /**
     * 解析时间字符串为毫秒。
     * 支持：300（秒）、10s、5m、1h、7d、1w、-1 / never / 永久
     */
    public static long parseDuration(String input, long defaultValue) {
        if (input == null || input.trim().isEmpty()) {
            return defaultValue;
        }
        String text = input.trim().toLowerCase(Locale.ROOT);
        if (text.equals("-1") || text.equals("never") || text.equals("永久") || text.equals("none")) {
            return -1L;
        }
        try {
            // 支持 0.5s、1.5m、250ms 这种小数写法。
            // 表编辑器会把 search-time 写成 1.5 这样的秒数，旧解析只认整数，
            // 重载后会误回默认值，这里统一按 double 解析。
            String number;
            double factor;
            if (text.endsWith("ms")) {
                number = text.substring(0, text.length() - 2);
                factor = 1.0D;
            } else {
                char unit = text.charAt(text.length() - 1);
                if (Character.isDigit(unit)) {
                    number = text;
                    factor = 1000.0D;
                } else {
                    number = text.substring(0, text.length() - 1);
                    switch (unit) {
                        case 's':
                            factor = 1000.0D;
                            break;
                        case 'm':
                            factor = 60.0D * 1000.0D;
                            break;
                        case 'h':
                            factor = 3600.0D * 1000.0D;
                            break;
                        case 'd':
                            factor = 86400.0D * 1000.0D;
                            break;
                        case 'w':
                            factor = 7.0D * 86400.0D * 1000.0D;
                            break;
                        default:
                            return defaultValue;
                    }
                }
            }
            double value = Double.parseDouble(number.trim());
            if (Double.isNaN(value) || Double.isInfinite(value)) {
                return defaultValue;
            }
            return Math.round(value * factor);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/Text.java:354", t);
            return defaultValue;
        }
    }

    /** 把毫秒转成 "5m" 这种简洁写法，用于配置文件回写 */
    public static String durationToConfig(long millis) {
        if (millis < 0) {
            return "-1";
        }
        if (millis % 86400000L == 0) {
            return (millis / 86400000L) + "d";
        }
        if (millis % 3600000L == 0) {
            return (millis / 3600000L) + "h";
        }
        if (millis % 60000L == 0) {
            return (millis / 60000L) + "m";
        }
        if (millis % 1000L != 0) {
            return millis + "ms";
        }
        return (millis / 1000L) + "s";
    }

    /** 首字母大写，用于展示 */
    public static String capitalize(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        if (input.length() == 1) {
            return input.toUpperCase(Locale.ROOT);
        }
        return input.substring(0, 1).toUpperCase(Locale.ROOT)
                + input.substring(1).toLowerCase(Locale.ROOT);
    }

    /** 截断纯文本（已去色）用于 1.8 的 32 字符界面标题限制，避免 createInventory 抛异常。 */
    public static String clipPlain(String input, int max) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        int limit = Math.max(1, max);
        return input.length() <= limit ? input : input.substring(0, limit);
    }

    /** 把下划线命名转成可读文本：BLOCK_CHEST_OPEN -> 方块箱子开启 */
    public static String readable(String raw) {
        if (raw == null) {
            return "";
        }
        String[] parts = raw.toLowerCase(Locale.ROOT).split("_");
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            builder.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1)).append(' ');
        }
        return builder.toString().trim();
    }


    private static final java.util.Map<String, String> MATERIAL_NAMES = new java.util.LinkedHashMap<String, String>();

    static {
        String[][] pairs = {
                {"AIR", "空气"}, {"DIRT", "泥土"}, {"GRASS_BLOCK", "草方块"}, {"STONE", "石头"},
                {"COBBLESTONE", "圆石"}, {"SAND", "沙子"}, {"GRAVEL", "砂砾"}, {"CLAY", "黏土"},
                {"STICK", "木棍"}, {"BUCKET", "桶"}, {"WATER_BUCKET", "水桶"}, {"LAVA_BUCKET", "岩浆桶"},
                {"MILK_BUCKET", "牛奶桶"}, {"FLINT_AND_STEEL", "打火石"}, {"SHEARS", "剪刀"},
                {"COMPASS", "指南针"}, {"CLOCK", "时钟"}, {"MAP", "地图"}, {"EMPTY_MAP", "空地图"},
                {"TORCH", "火把"}, {"LANTERN", "灯笼"}, {"SOUL_LANTERN", "灵魂灯笼"},
                {"GLASS", "玻璃"}, {"GLASS_PANE", "玻璃板"}, {"OAK_LOG", "橡木原木"},
                {"OAK_PLANKS", "橡木木板"}, {"OAK_SAPLING", "橡树树苗"}, {"BREAD", "面包"},
                {"APPLE", "苹果"}, {"GOLDEN_APPLE", "金苹果"},
                {"ARROW", "箭"}, {"SPECTRAL_ARROW", "光灵箭"}, {"COAL", "煤炭"}, {"CHARCOAL", "木炭"},
                {"IRON_INGOT", "铁锭"}, {"GOLD_INGOT", "金锭"}, {"DIAMOND", "钻石"}, {"EMERALD", "绿宝石"},
                {"NETHERITE_INGOT", "下界合金锭"}, {"LEATHER", "皮革"}, {"STRING", "线"}, {"BOW", "弓"},
                {"CROSSBOW", "弩"}, {"FISHING_ROD", "钓鱼竿"}, {"FLINT", "燧石"}, {"FEATHER", "羽毛"},
                {"BONE", "骨头"}, {"GUNPOWDER", "火药"}, {"REDSTONE", "红石"}, {"GLOWSTONE_DUST", "荧石粉"},
                {"BLAZE_POWDER", "烈焰粉"}, {"BLAZE_ROD", "烈焰棒"}, {"ENDER_PEARL", "末影珍珠"},
                {"ENDER_EYE", "末影之眼"}, {"SLIME_BALL", "黏液球"}, {"MAGMA_CREAM", "岩浆膏"},
                {"NETHER_WART", "下界疣"}, {"EXPERIENCE_BOTTLE", "附魔之瓶"}, {"BOOK", "书"},
                {"ENCHANTED_BOOK", "附魔书"}, {"PAPER", "纸"}, {"NAME_TAG", "命名牌"}, {"SADDLE", "鞍"},
                {"IRON_SWORD", "铁剑"}, {"IRON_AXE", "铁斧"}, {"IRON_PICKAXE", "铁镐"},
                {"IRON_SHOVEL", "铁锹"}, {"IRON_HELMET", "铁头盔"}, {"IRON_CHESTPLATE", "铁胸甲"},
                {"IRON_LEGGINGS", "铁护腿"}, {"IRON_BOOTS", "铁靴子"}, {"DIAMOND_SWORD", "钻石剑"},
                {"DIAMOND_AXE", "钻石斧"}, {"DIAMOND_PICKAXE", "钻石镐"}, {"DIAMOND_SHOVEL", "钻石锹"},
                {"DIAMOND_HELMET", "钻石头盔"}, {"DIAMOND_CHESTPLATE", "钻石胸甲"},
                {"DIAMOND_LEGGINGS", "钻石护腿"}, {"DIAMOND_BOOTS", "钻石靴子"},
                {"NETHERITE_SWORD", "下界合金剑"}, {"NETHERITE_AXE", "下界合金斧"},
                {"NETHERITE_PICKAXE", "下界合金镐"}, {"NETHERITE_HELMET", "下界合金头盔"},
                {"NETHERITE_CHESTPLATE", "下界合金胸甲"}, {"NETHERITE_LEGGINGS", "下界合金护腿"},
                {"NETHERITE_BOOTS", "下界合金靴子"}, {"GOLDEN_SWORD", "金剑"}, {"GOLDEN_AXE", "金斧"},
                {"GOLDEN_PICKAXE", "金镐"}, {"GOLDEN_HELMET", "金头盔"}, {"GOLDEN_CHESTPLATE", "金胸甲"},
                {"GOLDEN_LEGGINGS", "金护腿"}, {"GOLDEN_BOOTS", "金靴子"},
                {"WOODEN_SWORD", "木剑"}, {"WOODEN_AXE", "木斧"}, {"WOODEN_PICKAXE", "木镐"},
                {"WOODEN_SHOVEL", "木锹"}, {"STONE_SWORD", "石剑"}, {"STONE_AXE", "石斧"},
                {"STONE_PICKAXE", "石镐"}, {"STONE_SHOVEL", "石锹"}, {"LEATHER_HELMET", "皮革帽子"},
                {"LEATHER_CHESTPLATE", "皮革外套"}, {"LEATHER_LEGGINGS", "皮革裤子"}, {"LEATHER_BOOTS", "皮革靴子"},
                {"CHAINMAIL_HELMET", "锁链头盔"}, {"CHAINMAIL_CHESTPLATE", "锁链胸甲"},
                {"CHAINMAIL_LEGGINGS", "锁链护腿"}, {"CHAINMAIL_BOOTS", "锁链靴子"},
                {"SHIELD", "盾牌"}, {"TOTEM_OF_UNDYING", "不死图腾"}, {"ELYTRA", "鞘翅"},
                {"TRIDENT", "三叉戟"}, {"NETHER_STAR", "下界之星"}, {"DRAGON_BREATH", "龙息"},
                {"WHEAT", "小麦"}, {"WHEAT_SEEDS", "小麦种子"}, {"CARROT", "胡萝卜"}, {"POTATO", "马铃薯"},
                {"BEETROOT", "甜菜根"}, {"SUGAR_CANE", "甘蔗"}, {"MELON_SLICE", "西瓜片"},
                {"PUMPKIN_PIE", "南瓜派"}, {"COOKED_BEEF", "牛排"}, {"COOKED_PORKCHOP", "熟猪排"},
                {"COOKED_CHICKEN", "熟鸡肉"}, {"COOKED_MUTTON", "熟羊肉"}, {"COOKED_RABBIT", "熟兔肉"},
                {"COOKED_COD", "熟鳕鱼"}, {"COOKED_SALMON", "熟鲑鱼"}, {"CAKE", "蛋糕"}, {"COOKIE", "曲奇"},
                {"GOLDEN_CARROT", "金胡萝卜"}, {"GLISTERING_MELON_SLICE", "闪烁的西瓜片"},
                {"POTION", "药水"}, {"SPLASH_POTION", "喷溅药水"}, {"LINGERING_POTION", "滞留药水"},
                {"TNT", "TNT"}, {"CHEST", "箱子"}, {"TRAPPED_CHEST", "陷阱箱"}, {"BARREL", "木桶"},
                {"HOPPER", "漏斗"}, {"DISPENSER", "发射器"}, {"DROPPER", "投掷器"}, {"FURNACE", "熔炉"},
                {"BLAST_FURNACE", "高炉"}, {"SMOKER", "烟熏炉"}, {"CRAFTING_TABLE", "工作台"},
                {"ANVIL", "铁砧"}, {"ENCHANTING_TABLE", "附魔台"}, {"BREWING_STAND", "酿造台"},
                {"BEACON", "信标"}, {"LODESTONE", "磁石"}, {"RESPAWN_ANCHOR", "重生锚"},
                {"DIAMOND_BLOCK", "钻石块"}, {"IRON_BLOCK", "铁块"}, {"GOLD_BLOCK", "金块"},
                {"EMERALD_BLOCK", "绿宝石块"}, {"NETHERITE_BLOCK", "下界合金块"}, {"COAL_BLOCK", "煤炭块"},
                {"REDSTONE_BLOCK", "红石块"}, {"LAPIS_BLOCK", "青金石块"}, {"QUARTZ_BLOCK", "石英块"}
        };
        for (String[] pair : pairs) {
            MATERIAL_NAMES.put(pair[0], pair[1]);
        }
    }

    /** 常见材质的中文名；未知材质回退为可读英文名 */
    public static String materialName(String raw) {
        if (raw == null) {
            return "";
        }
        String name = raw.toUpperCase(Locale.ROOT);
        String exact = MATERIAL_NAMES.get(name);
        if (exact != null) {
            return exact;
        }
        String[] suffixes = {"_SWORD", "_AXE", "_PICKAXE", "_SHOVEL", "_SPADE", "_HELMET",
                "_CHESTPLATE", "_LEGGINGS", "_BOOTS", "_INGOT", "_ORE", "_BLOCK", "_PLANKS",
                "_LOG", "_WOOD", "_LEAVES", "_SEEDS", "_PANE", "_GLASS", "_DYE", "_TERRACOTTA",
                "_CONCRETE", "_WOOL", "_CARPET", "_SLAB", "_STAIRS", "_FENCE", "_DOOR",
                "_TRAPDOOR", "_BUTTON", "_PRESSURE_PLATE", "_BARS"};
        String[] zh = {"剑", "斧", "镐", "锹", "锹", "头盔", "胸甲", "护腿", "靴子", "锭",
                "矿石", "块", "木板", "原木", "木头", "树叶", "种子", "玻璃板", "玻璃", "染料",
                "陶瓦", "混凝土", "羊毛", "地毯", "台阶", "楼梯", "栅栏", "门", "活板门",
                "按钮", "压力板", "栏杆"};
        for (int i = 0; i < suffixes.length; i++) {
            if (name.endsWith(suffixes[i])) {
                String base = name.substring(0, name.length() - suffixes[i].length());
                String baseZh = MATERIAL_NAMES.get(base);
                if (baseZh == null) {
                    baseZh = capitalize(base.toLowerCase(Locale.ROOT));
                }
                return baseZh + zh[i];
            }
        }
        return readable(raw);
    }

    /** 拼接字符串数组 */
    public static String join(String[] array, String separator, int start) {
        StringBuilder builder = new StringBuilder();
        for (int i = start; i < array.length; i++) {
            if (builder.length() > 0) {
                builder.append(separator);
            }
            builder.append(array[i]);
        }
        return builder.toString();
    }
}
