package com.xrsearch.util;

import org.bukkit.Material;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 材质兼容工具。
 * <p>
 * 1.13 把 Material 从「数字 ID + 数据值」改成了「扁平化名称」，
 * 例如 1.12 的 WOOL:14 在 1.13 变成了 RED_WOOL。
 * 为了让同一份配置能在 1.8 ~ 26.4 上通用，这里内置了双向映射表。
 * <p>
 * 配置里写旧名字或新名字都可以，插件会自动找当前版本存在的那个。
 */
public final class MaterialCompat {

    /** 旧名称 -> 新名称 */
    private static final Map<String, String> OLD_TO_NEW = new HashMap<String, String>();

    /** 新名称 -> 旧名称 */
    private static final Map<String, String> NEW_TO_OLD = new HashMap<String, String>();

    /** 羊毛等 16 色材质的颜色后缀 */
    private static final String[] COLORS = {
            "WHITE", "ORANGE", "MAGENTA", "LIGHT_BLUE", "YELLOW", "LIME", "PINK", "GRAY",
            "LIGHT_GRAY", "CYAN", "PURPLE", "BLUE", "BROWN", "GREEN", "RED", "BLACK"
    };

    private MaterialCompat() {
    }

    /**
     * 注册一对映射。
     */
    private static void register(String oldName, String newName) {
        OLD_TO_NEW.put(oldName.toUpperCase(Locale.ROOT), newName.toUpperCase(Locale.ROOT));
        NEW_TO_OLD.put(newName.toUpperCase(Locale.ROOT), oldName.toUpperCase(Locale.ROOT));
    }

    static {
        // ---------- 带数据值的 16 色材质 ----------
        String[] colorOld = {"WOOL", "STAINED_CLAY", "STAINED_GLASS", "STAINED_GLASS_PANE",
                "CARPET", "CONCRETE", "CONCRETE_POWDER"};
        String[] colorNew = {"WOOL", "TERRACOTTA", "STAINED_GLASS", "STAINED_GLASS_PANE",
                "CARPET", "CONCRETE", "CONCRETE_POWDER"};
        for (int i = 0; i < colorOld.length; i++) {
            for (int c = 0; c < COLORS.length; c++) {
                register(colorOld[i] + ":" + c, COLORS[c] + "_" + colorNew[i]);
            }
        }
        // 1.12 及以前的「硬化粘土」在 1.13 叫陶瓦
        register("HARD_CLAY", "TERRACOTTA");
        register("STAINED_CLAY", "TERRACOTTA");
        // 不带颜色后缀的旧基名等价于 0 号颜色；1.13+ 已没有 WOOL/CARPET 这类基名。
        // 这些映射只在没有更具体的 “名称:数据值” 映射时才会用到。
        register("WOOL", "WHITE_WOOL");
        register("CARPET", "WHITE_CARPET");
        register("CONCRETE", "WHITE_CONCRETE");
        register("CONCRETE_POWDER", "WHITE_CONCRETE_POWDER");
        register("STAINED_GLASS", "WHITE_STAINED_GLASS");
        register("STAINED_GLASS_PANE", "WHITE_STAINED_GLASS_PANE");

        // ---------- 常用方块 ----------
        register("GRASS", "GRASS_BLOCK");
        register("MYCEL", "MYCELIUM");
        register("SNOW_BLOCK", "SNOW_BLOCK");
        register("SOIL", "FARMLAND");
        register("WOOD", "OAK_WOOD");
        register("LOG", "OAK_LOG");
        register("LEAVES", "OAK_LEAVES");
        register("SAPLING", "OAK_SAPLING");
        register("WOOD_STEP", "OAK_SLAB");
        register("STEP", "STONE_SLAB");
        register("DOUBLE_STEP", "SMOOTH_STONE_SLAB");
        register("WOOD_DOUBLE_STEP", "OAK_SLAB");
        register("BRICK", "BRICKS");
        register("SMOOTH_BRICK", "STONE_BRICKS");
        register("SMOOTH_STAIRS", "STONE_BRICK_STAIRS");
        register("COBBLE_WALL", "COBBLESTONE_WALL");
        register("FENCE", "OAK_FENCE");
        register("FENCE_GATE", "OAK_FENCE_GATE");
        register("WOOD_STAIRS", "OAK_STAIRS");
        register("WOODEN_DOOR", "OAK_DOOR");
        register("TRAP_DOOR", "OAK_TRAPDOOR");
        register("IRON_FENCE", "IRON_BARS");
        register("THIN_GLASS", "GLASS_PANE");

        // ---------- 常用物品 ----------
        register("INK_SACK", "INK_SAC");
        register("INK_SACK:3", "COCOA_BEANS");
        register("INK_SACK:4", "LAPIS_LAZULI");
        register("SULPHUR", "GUNPOWDER");
        register("EXP_BOTTLE", "EXPERIENCE_BOTTLE");
        register("WATCH", "CLOCK");
        register("COMPASS", "COMPASS");
        register("SNOW_BALL", "SNOWBALL");
        register("SLIME_BALL", "SLIME_BALL");
        register("FIREWORK", "FIREWORK_ROCKET");
        register("FIREBALL", "FIRE_CHARGE");
        register("NETHER_STALK", "NETHER_WART");
        register("NETHER_BRICK_ITEM", "NETHER_BRICK");
        register("QUARTZ", "QUARTZ");
        register("EMPTY_MAP", "MAP");
        register("MAP", "FILLED_MAP");
        register("BOOK_AND_QUILL", "WRITABLE_BOOK");
        register("WRITTEN_BOOK", "WRITTEN_BOOK");
        register("GOLD_RECORD", "MUSIC_DISC_13");
        register("GREEN_RECORD", "MUSIC_DISC_CAT");
        register("RECORD_3", "MUSIC_DISC_BLOCKS");
        register("RECORD_4", "MUSIC_DISC_CHIRP");
        register("RECORD_5", "MUSIC_DISC_FAR");
        register("RECORD_6", "MUSIC_DISC_MALL");
        register("RECORD_7", "MUSIC_DISC_MELLOHI");
        register("RECORD_8", "MUSIC_DISC_STAL");
        register("RECORD_9", "MUSIC_DISC_STRAD");
        register("RECORD_10", "MUSIC_DISC_WARD");
        register("RECORD_11", "MUSIC_DISC_11");
        register("RECORD_12", "MUSIC_DISC_WAIT");
        register("SKULL_ITEM", "PLAYER_HEAD");
        register("SKULL_ITEM:0", "SKELETON_SKULL");
        register("SKULL_ITEM:1", "WITHER_SKELETON_SKULL");
        register("SKULL_ITEM:2", "ZOMBIE_HEAD");
        register("SKULL_ITEM:3", "PLAYER_HEAD");
        register("SKULL_ITEM:4", "CREEPER_HEAD");
        register("SKULL_ITEM:5", "DRAGON_HEAD");

        // ---------- 工具与武器 ----------
        register("WOOD_SWORD", "WOODEN_SWORD");
        register("WOOD_AXE", "WOODEN_AXE");
        register("WOOD_PICKAXE", "WOODEN_PICKAXE");
        register("WOOD_SPADE", "WOODEN_SHOVEL");
        register("WOOD_HOE", "WOODEN_HOE");
        register("STONE_SPADE", "STONE_SHOVEL");
        register("IRON_SPADE", "IRON_SHOVEL");
        register("GOLD_SPADE", "GOLDEN_SHOVEL");
        register("DIAMOND_SPADE", "DIAMOND_SHOVEL");
        register("GOLD_SWORD", "GOLDEN_SWORD");
        register("GOLD_AXE", "GOLDEN_AXE");
        register("GOLD_PICKAXE", "GOLDEN_PICKAXE");
        register("GOLD_HOE", "GOLDEN_HOE");
        register("GOLD_HELMET", "GOLDEN_HELMET");
        register("GOLD_CHESTPLATE", "GOLDEN_CHESTPLATE");
        register("GOLD_LEGGINGS", "GOLDEN_LEGGINGS");
        register("GOLD_BOOTS", "GOLDEN_BOOTS");
        register("GOLD_INGOT", "GOLD_INGOT");
        register("GOLD_NUGGET", "GOLD_NUGGET");
        register("GOLD_BLOCK", "GOLD_BLOCK");
        register("GOLD_ORE", "GOLD_ORE");

        // ---------- 盔甲 ----------
        register("LEATHER_HELMET", "LEATHER_HELMET");
        register("CHAINMAIL_HELMET", "CHAINMAIL_HELMET");
        register("IRON_HELMET", "IRON_HELMET");
        register("DIAMOND_HELMET", "DIAMOND_HELMET");

        // ---------- 生物蛋 / 其他 ----------
        register("MONSTER_EGG", "ZOMBIE_SPAWN_EGG");
        register("MONSTER_EGG:50", "CREEPER_SPAWN_EGG");
        register("MONSTER_EGG:51", "SKELETON_SPAWN_EGG");
        register("MONSTER_EGG:54", "ZOMBIE_SPAWN_EGG");
        register("MONSTER_EGG:95", "WOLF_SPAWN_EGG");
        register("MONSTER_EGG:120", "VILLAGER_SPAWN_EGG");

        // ---------- 1.13 之后又改名的少数物品 ----------
        register("GRASS_PATH", "DIRT_PATH");
        register("SCUTE", "TURTLE_SCUTE");
        register("CACTUS_GREEN", "GREEN_DYE");
        register("DANDELION_YELLOW", "YELLOW_DYE");
        register("ROSE_RED", "RED_DYE");
        register("BONE_MEAL", "BONE_MEAL");
        register("SIGN", "OAK_SIGN");
        register("WALL_SIGN", "OAK_WALL_SIGN");
        register("WOOD_PLATE", "OAK_PRESSURE_PLATE");
        register("STONE_PLATE", "STONE_PRESSURE_PLATE");
        register("IRON_PLATE", "HEAVY_WEIGHTED_PRESSURE_PLATE");
        register("GOLD_PLATE", "LIGHT_WEIGHTED_PRESSURE_PLATE");
    }

    /**
     * 把任意写法的材质名转成当前服务端能识别的 Material。
     *
     * @param input 支持 "WOOL:14"、"RED_WOOL"、"red_wool"、"DIAMOND_SWORD"
     * @return 找不到时返回 null
     */
    public static Material match(String input) {
        if (input == null || input.trim().isEmpty()) {
            return null;
        }
        String raw = input.trim().toUpperCase(Locale.ROOT);

        // 0) 带数据值的旧名称（WOOL:14）优先查显式映射。
        // 某些 1.13+ 核心的 Material.matchMaterial("WOOL:14") 会返回 WOOL，
        // 若先走“直接匹配”，就会把红色羊毛误当成白色羊毛。
        if (raw.indexOf(':') > 0) {
            String specific = OLD_TO_NEW.get(raw);
            if (specific != null) {
                Material specificMaterial = Material.matchMaterial(specific);
                if (specificMaterial != null) {
                    return specificMaterial;
                }
            }
        }

        // 1) 直接匹配（新版本名称、1.8 通用名称）
        Material direct = Material.matchMaterial(raw);
        if (direct != null) {
            return direct;
        }

        // 2) 处理 "名称:数据值"
        String namePart = raw;
        int data = -1;
        int colon = raw.indexOf(':');
        if (colon > 0) {
            namePart = raw.substring(0, colon);
            try {
                data = Integer.parseInt(raw.substring(colon + 1));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/MaterialCompat.java:221", t);
                data = -1;
            }
        }

        // 3) 旧名 -> 新名
        String mapped = OLD_TO_NEW.get(raw);
        if (mapped == null && data >= 0) {
            mapped = OLD_TO_NEW.get(namePart + ":" + data);
        }
        if (mapped == null) {
            mapped = OLD_TO_NEW.get(namePart);
        }
        if (mapped != null) {
            Material material = Material.matchMaterial(mapped);
            if (material != null) {
                return material;
            }
        }

        // 4) 新名 -> 旧名（配置写的是 1.13 名称，但服务端是 1.8-1.12）
        String legacy = NEW_TO_OLD.get(raw);
        if (legacy != null) {
            // 旧名称可能带数据值，例如 RED_WOOL 在 1.8 对应 WOOL:14；
            // Material.matchMaterial("WOOL:14") 在部分 1.8 核心上返回 null，
            // 必须先拆成基础材质再匹配，数据值由 ItemUtil.dataOf 单独处理。
            String legacyName = legacy;
            int legacyColon = legacy.indexOf(':');
            if (legacyColon > 0) {
                legacyName = legacy.substring(0, legacyColon);
            }
            Material material = Material.matchMaterial(legacyName);
            if (material != null) {
                return material;
            }
        }

        // 5) 直接按名称再试一次（忽略数据值）
        return Material.matchMaterial(namePart);
    }

    /**
     * 解析材质对应的数据值（仅 1.12 及以下有意义）。
     * 例如 WOOL:14 -> 14
     */
    public static short dataOf(String input) {
        if (input == null) {
            return 0;
        }
        int colon = input.indexOf(':');
        if (colon > 0) {
            try {
                return Short.parseShort(input.substring(colon + 1).trim());
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/MaterialCompat.java:274", t);
                return 0;
            }
        }
        // 从颜色名推断
        String upper = input.toUpperCase(Locale.ROOT);
        for (int i = 0; i < COLORS.length; i++) {
            if (upper.startsWith(COLORS[i] + "_")) {
                return (short) i;
            }
        }
        return 0;
    }

    /** 判断某个材质名在当前服务端是否存在 */
    public static boolean exists(String input) {
        return match(input) != null;
    }

    /** 取第一个存在的材质，用于跨版本默认图标 */
    public static Material firstOf(String... names) {
        for (String name : names) {
            Material material = match(name);
            if (material != null) {
                return material;
            }
        }
        return Material.STONE;
    }
}
