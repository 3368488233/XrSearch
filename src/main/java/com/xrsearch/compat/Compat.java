package com.xrsearch.compat;

import org.bukkit.Bukkit;
import org.bukkit.Effect;
import org.bukkit.block.Block;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 全版本兼容层。
 * <p>
 * 本插件使用 1.8.8 的 API 编译，因此可以在 1.8 ~ 26.4 的所有服务端上加载。
 * 但高版本新增的 API（BossBar、粒子、ActionBar、CustomModelData 等）不能直接调用，
 * 这里全部通过反射调用，低版本找不到方法时自动降级，不会抛异常。
 */
public final class Compat {

    /** 服务端次版本号，例如 1.8.8 -> 8，1.21.4 -> 21 */
    private static int minorVersion = 8;

    /** 完整版本号，例如 1.8.8 */
    private static String versionText = "1.8.8";

    /** 是否为 Folia 服务端 */
    private static boolean folia = false;

    /** 是否支持 1.9+ 的字符串音效（点分命名） */
    private static boolean modernSound = false;

    /** 1.13+ 的扁平化材质 */
    private static boolean flattened = false;

    /** 是否已经初始化 */
    private static boolean initialized = false;

    /** 1.13 名称 -> 1.8 音效枚举名 */
    private static final Map<String, String> SOUND_TO_18 = new HashMap<String, String>();

    /** 1.13 名称 -> 1.9-1.12 的资源路径特例 */
    private static final Map<String, String> SOUND_TO_19 = new HashMap<String, String>();

    // 反射结果缓存：这些方法在搜刮过程中会被高频调用
    private static final Object NONE = new Object();
    private static final Map<String, Object> PARTICLE_CACHE = new ConcurrentHashMap<String, Object>();
    private static final Map<String, Effect> EFFECT_CACHE = new ConcurrentHashMap<String, Effect>();
    private static final Map<String, Object> ENCHANTMENT_CACHE = new ConcurrentHashMap<String, Object>();
    private static Class<?> particleClass;
    private static Method particleSpawnMethod;
    private static volatile boolean particleResolved = false;
    private static Method mainHandGet;
    private static volatile boolean mainHandResolved = false;
    private static Method actionBarMethod;
    private static Method spigotMethod;
    /** 延迟解析的 Spigot 发送方法；动作栏可能从多个区域线程首次触发，必须保证可见性。 */
    private static volatile Method spigotSendMessage;
    private static Object actionBarEnum;
    private static Constructor<?> textComponentConstructor;
    private static Class<?> componentArrayClass;
    private static volatile boolean actionBarResolved = false;
    private static Method customModelSet;
    private static Method customModelGet;
    private static volatile boolean customModelResolved = false;
    /** 物品 Meta 兼容方法只解析一次：战利品表加载/网页序列化会反复读取同一批物品。 */
    private static Method unbreakableSetMethod;
    private static Method unbreakableGetMethod;
    private static volatile boolean unbreakableResolved = false;
    private static Method skullOwnerSetMethod;
    private static volatile boolean skullOwnerResolved = false;
    private static Method targetBlockExactMethod;
    private static volatile boolean targetBlockResolved = false;
    /** 1.13+ 音效路径缓存：搜刮时每次揭晓都会播放音效，避免反复 lower/replace。 */
    private static final Map<String, String> SOUND_PATH_CACHE = new ConcurrentHashMap<String, String>();
    /** 标题方法缓存：每局搜刮只调用两次，但没必要每次重新反射。 */
    private static Method title5Method;
    private static Method title2Method;
    private static volatile boolean titleResolved = false;
    /** BossBar 探测缓存：0=未探测，1=可用，2=不可用。 */
    private static volatile int bossBarState = 0;

    static {
        // ---------- 箱子与界面 ----------
        SOUND_TO_18.put("BLOCK_CHEST_OPEN", "CHEST_OPEN");
        SOUND_TO_18.put("BLOCK_CHEST_CLOSE", "CHEST_CLOSE");
        SOUND_TO_18.put("BLOCK_CHEST_LOCKED", "NOTE_BASS");
        SOUND_TO_18.put("BLOCK_ENDER_CHEST_OPEN", "CHEST_OPEN");
        SOUND_TO_18.put("BLOCK_ENDER_CHEST_CLOSE", "CHEST_CLOSE");
        SOUND_TO_18.put("UI_BUTTON_CLICK", "CLICK");
        SOUND_TO_18.put("BLOCK_LEVER_CLICK", "CLICK");
        SOUND_TO_18.put("BLOCK_NOTE_BLOCK_HAT", "NOTE_STICKS");
        SOUND_TO_18.put("BLOCK_NOTE_BLOCK_PLING", "NOTE_PLING");
        SOUND_TO_18.put("BLOCK_NOTE_BLOCK_BASS", "NOTE_BASS");
        SOUND_TO_18.put("BLOCK_NOTE_BLOCK_SNARE", "NOTE_SNARE");
        SOUND_TO_18.put("BLOCK_NOTE_BLOCK_HARP", "NOTE_PIANO");

        // ---------- 物品 ----------
        SOUND_TO_18.put("ENTITY_ITEM_PICKUP", "ITEM_PICKUP");
        SOUND_TO_18.put("ENTITY_ITEM_BREAK", "ITEM_BREAK");
        SOUND_TO_18.put("ENTITY_EXPERIENCE_ORB_PICKUP", "ORB_PICKUP");
        SOUND_TO_18.put("ENTITY_PLAYER_LEVELUP", "LEVEL_UP");
        SOUND_TO_18.put("ENTITY_ARROW_HIT_PLAYER", "SUCCESSFUL_HIT");

        // ---------- 生物 ----------
        SOUND_TO_18.put("ENTITY_VILLAGER_NO", "VILLAGER_NO");
        SOUND_TO_18.put("ENTITY_VILLAGER_YES", "VILLAGER_YES");
        SOUND_TO_18.put("ENTITY_VILLAGER_TRADE", "VILLAGER_HAGGLE");
        SOUND_TO_18.put("ENTITY_ENDERMAN_TELEPORT", "ENDERMAN_TELEPORT");
        SOUND_TO_18.put("ENTITY_ZOMBIE_AMBIENT", "ZOMBIE_IDLE");
        SOUND_TO_18.put("ENTITY_ZOMBIE_DEATH", "ZOMBIE_DEATH");
        SOUND_TO_18.put("ENTITY_CREEPER_PRIMED", "CREEPER_HISS");
        SOUND_TO_18.put("ENTITY_PLAYER_HURT", "HURT_FLESH");
        SOUND_TO_18.put("ENTITY_GENERIC_EXPLODE", "EXPLODE");

        // ---------- 方块 ----------
        SOUND_TO_18.put("BLOCK_ANVIL_USE", "ANVIL_USE");
        SOUND_TO_18.put("BLOCK_ANVIL_LAND", "ANVIL_LAND");
        SOUND_TO_18.put("BLOCK_GLASS_BREAK", "GLASS");
        SOUND_TO_18.put("BLOCK_STONE_BREAK", "DIG_STONE");
        SOUND_TO_18.put("BLOCK_WOOD_BREAK", "DIG_WOOD");
        SOUND_TO_18.put("BLOCK_GRAVEL_BREAK", "DIG_GRAVEL");
        SOUND_TO_18.put("BLOCK_SAND_BREAK", "DIG_SAND");
        SOUND_TO_18.put("BLOCK_GRASS_BREAK", "DIG_GRASS");
        SOUND_TO_18.put("BLOCK_FIRE_AMBIENT", "FIRE");
        SOUND_TO_18.put("BLOCK_WATER_AMBIENT", "SWIM");

        // ---------- 1.9-1.12 的资源路径特例 ----------
        // 这几组在 1.13 被重命名，老版本要用旧路径
        SOUND_TO_19.put("BLOCK_NOTE_BLOCK_HAT", "block.note.hat");
        SOUND_TO_19.put("BLOCK_NOTE_BLOCK_PLING", "block.note.pling");
        SOUND_TO_19.put("BLOCK_NOTE_BLOCK_BASS", "block.note.bass");
        SOUND_TO_19.put("BLOCK_NOTE_BLOCK_SNARE", "block.note.snare");
        SOUND_TO_19.put("BLOCK_NOTE_BLOCK_HARP", "block.note.harp");
        SOUND_TO_19.put("BLOCK_CHEST_LOCKED", "block.chest.close");
    }

    private Compat() {
    }

    /** 插件启动时调用一次，探测服务端版本 */
    public static void init() {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            String bukkitVersion = Bukkit.getBukkitVersion(); // 1.21.4-R0.1-SNAPSHOT / 26.4-rc-2.build.48-alpha
            versionText = bukkitVersion.split("-")[0];
            String[] parts = versionText.split("\\.");
            if (parts.length >= 2) {
                int first = Integer.parseInt(parts[0]);
                if (first >= 26) {
                    // 2026 年起 Mojang 改用年份版本号：26.1 / 26.2 / 26.3 / 26.4...
                    // 这些版本都属于 1.21 之后的现代版本，不能再按 parts[1] 解析
                    // 26.x 各小版本共用同一套扁平化/音效分支，因此只需归入现代档。
                    minorVersion = 26;
                } else {
                    minorVersion = Integer.parseInt(parts[1]);
                }
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:175", t);
            minorVersion = 8;
            versionText = "1.8.8";
        }
        modernSound = minorVersion >= 9;
        flattened = minorVersion >= 13;

        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            folia = true;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:185", t);
            folia = false;
        }
        // 版本号已确定，清掉可能早于 init 的缓存。
        bossBarState = 0;
    }

    /** 完整版本文本 */
    public static String version() {
        return versionText;
    }

    /** 当前是否为 Folia 服务端 */
    public static boolean isFolia() {
        return folia;
    }

    /** 判断服务端是否 >= 指定次版本 */
    public static boolean isAtLeast(int minor) {
        return minorVersion >= minor;
    }

    /** 兼容模式描述，用于 /xrs version */
    public static String compatName() {
        if (folia) {
            return "Folia";
        }
        if (flattened) {
            return "1.13+ 扁平化";
        }
        return "1.8 传统模式";
    }

    // ============================================================
    //  音效
    // ============================================================

    /**
     * 播放音效。
     * 配置里可以写 1.13 的名称（BLOCK_CHEST_OPEN），也可以写 1.8 的名称（CHEST_OPEN）。
     */
    public static void playSound(Player player, String sound, float volume, float pitch) {
        if (player == null || sound == null || sound.trim().isEmpty()) {
            return;
        }
        String key = sound.trim().toUpperCase(Locale.ROOT);
        try {
            if (modernSound) {
                player.playSound(player.getLocation(), toSoundPath(key), volume, pitch);
                return;
            }
            Sound legacy = resolveLegacySound(key);
            if (legacy != null) {
                player.playSound(player.getLocation(), legacy, volume, pitch);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:240", t);
            // 音效不是关键功能，失败就静默
        }
    }

    /** 把 1.13 音效名转成 1.9+ 的资源路径 */
    private static String toSoundPath(String key) {
        String cached = SOUND_PATH_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        String path;
        if (minorVersion < 13 && SOUND_TO_19.containsKey(key)) {
            path = SOUND_TO_19.get(key);
        } else {
            String lower = key.toLowerCase(Locale.ROOT);
            // 1.13+ 的音符盒音效路径是 block.note_block.xxx，
            // 不是把 BLOCK_NOTE_BLOCK_HAT 逐段替换成 block.note.block.hat。
            // 26.4 客户端会对后者报 unknown soundEvent，默认 tick 音效因此静音。
            if (lower.startsWith("block_note_block_")) {
                path = "block.note_block." + lower.substring("block_note_block_".length());
                // 唱片特例
            } else if (lower.startsWith("music_disc_")) {
                path = "music_disc." + lower.substring("music_disc_".length());
            } else if (lower.startsWith("record_")) {
                path = "records." + lower.substring("record_".length());
            } else {
                path = lower.replace('_', '.');
            }
        }
        // 音效名来自配置，数量有限；设上限防止异常配置无限撑大缓存。
        if (SOUND_PATH_CACHE.size() < 256) {
            SOUND_PATH_CACHE.put(key, path);
        }
        return path;
    }

    /** 把 1.13 音效名转成 1.8 的 Sound 枚举 */
    private static Sound resolveLegacySound(String key) {
        String mapped = SOUND_TO_18.get(key);
        if (mapped != null) {
            Sound sound = valueOfSound(mapped);
            if (sound != null) {
                return sound;
            }
        }
        Sound direct = valueOfSound(key);
        if (direct != null) {
            return direct;
        }
        // 去掉 BLOCK_ / ENTITY_ 前缀再试一次
        String[] prefixes = {"BLOCK_", "ENTITY_", "ITEM_", "UI_"};
        for (String prefix : prefixes) {
            if (key.startsWith(prefix)) {
                Sound sound = valueOfSound(key.substring(prefix.length()));
                if (sound != null) {
                    return sound;
                }
            }
        }
        return null;
    }

    private static Sound valueOfSound(String name) {
        try {
            return Sound.valueOf(name);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:306", t);
            return null;
        }
    }

    // ============================================================
    //  标题 / 动作栏
    // ============================================================

    /**
     * 发送标题。
     * 1.11+ 用 5 参数版本，1.8-1.10 用 2 参数版本，都不支持时退回动作栏。
     */
    public static void sendTitle(Player player, String title, String subtitle, int fadeIn, int stay, int fadeOut) {
        if (player == null) {
            return;
        }
        resolveTitle(player);
        if (title5Method != null) {
            try {
                title5Method.invoke(player, title, subtitle, fadeIn, stay, fadeOut);
                return;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:328", t);
                // 方法存在但当前实现不兼容，继续尝试 2 参数版本
            }
        }
        if (title2Method != null) {
            try {
                title2Method.invoke(player, title, subtitle);
                return;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:336", t);
                // 继续降级
            }
        }
        if (subtitle != null && !subtitle.isEmpty()) {
            sendActionBar(player, subtitle);
        }
    }

    /** 解析并缓存 Player#sendTitle；只解析一次，避免每次搜刮重复反射。 */
    private static synchronized void resolveTitle(Player player) {
        if (titleResolved) {
            return;
        }
        try {
            title5Method = Player.class.getMethod("sendTitle", String.class, String.class,
                    int.class, int.class, int.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:353", t);
            try {
                title5Method = player.getClass().getMethod("sendTitle", String.class, String.class,
                        int.class, int.class, int.class);
            } catch (Throwable t2) {
                title5Method = null;
            }
        }
        try {
            title2Method = Player.class.getMethod("sendTitle", String.class, String.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:363", t);
            try {
                title2Method = player.getClass().getMethod("sendTitle", String.class, String.class);
            } catch (Throwable t2) {
                title2Method = null;
            }
        }
        titleResolved = true;
    }

    /**
     * 发送动作栏消息。
     * 依次尝试：Paper 的 sendActionBar -> Spigot 的 ChatMessageType -> 放弃。
     */
    public static void sendActionBar(Player player, String message) {
        if (player == null || message == null) {
            return;
        }
        resolveActionBar();
        try {
            if (actionBarMethod != null) {
                actionBarMethod.invoke(player, message);
                return;
            }
            if (spigotMethod == null || actionBarEnum == null
                    || textComponentConstructor == null || componentArrayClass == null) {
                return;
            }
            Object spigot = spigotMethod.invoke(player);
            if (spigotSendMessage == null) {
                Class<?> chatMessageTypeClass = Class.forName("net.md_5.bungee.api.ChatMessageType");
                spigotSendMessage = spigot.getClass().getMethod("sendMessage", chatMessageTypeClass,
                        componentArrayClass);
            }
            Object component = textComponentConstructor.newInstance(message);
            Object array = Array.newInstance(componentArrayClass.getComponentType(), 1);
            Array.set(array, 0, component);
            spigotSendMessage.invoke(spigot, actionBarEnum, array);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:401", t);
            // 1.8 没有动作栏，静默失败
        }
    }

    private static synchronized void resolveActionBar() {
        if (actionBarResolved) {
            return;
        }
        try {
            actionBarMethod = Player.class.getMethod("sendActionBar", String.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:412", t);
            actionBarMethod = null;
        }
        try {
            spigotMethod = Player.class.getMethod("spigot");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:417", t);
            spigotMethod = null;
        }
        try {
            Class<?> chatMessageTypeClass = Class.forName("net.md_5.bungee.api.ChatMessageType");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object value = Enum.valueOf((Class<Enum>) chatMessageTypeClass, "ACTION_BAR");
            actionBarEnum = value;
            Class<?> textComponentClass = Class.forName("net.md_5.bungee.api.chat.TextComponent");
            textComponentConstructor = textComponentClass.getConstructor(String.class);
            componentArrayClass = Class.forName("[Lnet.md_5.bungee.api.chat.BaseComponent;");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:428", t);
            actionBarEnum = null;
            textComponentConstructor = null;
            componentArrayClass = null;
        }
        actionBarResolved = true;
    }

    // ============================================================
    //  粒子
    // ============================================================

    /**
     * 生成粒子。
     * 1.9+ 用 Particle 枚举，1.8 用 Effect 枚举。
     */
    public static void spawnParticle(Location location, String particleName, int count,
                                     double offsetX, double offsetY, double offsetZ, double extra) {
        if (location == null || location.getWorld() == null || particleName == null || particleName.isEmpty()) {
            return;
        }
        if (modernSound) {
            try {
                resolveParticleMethod();
                if (particleClass != null && particleSpawnMethod != null) {
                    String key = particleName.toUpperCase(Locale.ROOT);
                    Object particle = PARTICLE_CACHE.get(key);
                    if (particle == null) {
                        particle = resolveParticle(particleClass, particleName);
                        PARTICLE_CACHE.put(key, particle == null ? NONE : particle);
                    }
                    if (particle != NONE) {
                        particleSpawnMethod.invoke(location.getWorld(), particle, location, count,
                                offsetX, offsetY, offsetZ, extra);
                        return;
                    }
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:465", t);
                // 降级到 1.8 的 Effect
            }
        }
        try {
            String key = particleName.toUpperCase(Locale.ROOT);
            Effect effect = EFFECT_CACHE.get(key);
            if (effect == null) {
                effect = resolveEffect(particleName);
                if (effect != null) {
                    EFFECT_CACHE.put(key, effect);
                }
            }
            if (effect != null) {
                location.getWorld().playEffect(location, effect, 0);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:481", t);
            // 忽略
        }
    }

    private static synchronized void resolveParticleMethod() {
        if (particleResolved) {
            return;
        }
        try {
            particleClass = Class.forName("org.bukkit.Particle");
            particleSpawnMethod = World.class.getMethod("spawnParticle", particleClass, Location.class,
                    int.class, double.class, double.class, double.class, double.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:494", t);
            particleClass = null;
            particleSpawnMethod = null;
        }
        // 所有字段写完之后再置位：其它区域线程看到 true 时一定能看到完整的方法引用。
        particleResolved = true;
    }

    /** 解析 Particle 字段，兼容 1.20.5 的改名 */
    private static Object resolveParticle(Class<?> particleClass, String name) {
        String[] candidates = particleCandidates(name);
        for (String candidate : candidates) {
            try {
                Field field = particleClass.getField(candidate);
                return field.get(null);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:509", t);
                // 继续
            }
            try {
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object value = Enum.valueOf((Class<Enum>) particleClass, candidate);
                return value;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:516", t);
                // 继续
            }
        }
        return null;
    }

    private static String[] particleCandidates(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (upper.equals("CRIT_MAGIC")) {
            return new String[]{"CRIT_MAGIC", "CRIT"};
        }
        if (upper.equals("FIREWORKS_SPARK")) {
            return new String[]{"FIREWORKS_SPARK", "FIREWORK"};
        }
        if (upper.equals("VILLAGER_HAPPY")) {
            return new String[]{"VILLAGER_HAPPY", "HAPPY_VILLAGER"};
        }
        if (upper.equals("SPELL_WITCH")) {
            return new String[]{"SPELL_WITCH", "WITCH"};
        }
        if (upper.equals("REDSTONE")) {
            return new String[]{"REDSTONE", "DUST"};
        }
        if (upper.equals("EXPLOSION_NORMAL")) {
            return new String[]{"EXPLOSION_NORMAL", "POOF"};
        }
        if (upper.equals("EXPLOSION_LARGE")) {
            return new String[]{"EXPLOSION_LARGE", "EXPLOSION"};
        }
        return new String[]{upper};
    }

    /** 1.8 的 Effect 解析 */
    private static Effect resolveEffect(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        String mapped;
        if (upper.equals("CRIT_MAGIC") || upper.equals("CRIT")) {
            mapped = "CRIT";
        } else if (upper.equals("FIREWORKS_SPARK") || upper.equals("FIREWORK")) {
            mapped = "FIREWORKS_SPARK";
        } else if (upper.equals("VILLAGER_HAPPY") || upper.equals("HAPPY_VILLAGER")) {
            mapped = "HAPPY_VILLAGER";
        } else if (upper.equals("SPELL_WITCH") || upper.equals("WITCH")) {
            mapped = "WITCH";
        } else {
            mapped = upper;
        }
        try {
            return Effect.valueOf(mapped);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:566", t);
            return null;
        }
    }

    // ============================================================
    //  物品与 Meta
    // ============================================================

    /** 取玩家主手物品（1.9+ 与 1.8 兼容） */
    public static ItemStack getItemInMainHand(Player player) {
        if (player == null) {
            return null;
        }
        resolveMainHand(player);
        if (mainHandGet == null) {
            return player.getItemInHand();
        }
        try {
            return (ItemStack) mainHandGet.invoke(player.getInventory());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:586", t);
            return player.getItemInHand();
        }
    }

    private static synchronized void resolveMainHand(Player player) {
        if (mainHandResolved) {
            return;
        }
        try {
            mainHandGet = player.getInventory().getClass().getMethod("getItemInMainHand");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:597", t);
            mainHandGet = null;
        }
        mainHandResolved = true;
    }

    /** 只解析一次 1.13+ 的 getTargetBlockExact；字段写完之后再置位，保证跨区域线程可见。 */
    private static synchronized void resolveTargetBlock() {
        if (targetBlockResolved) {
            return;
        }
        try {
            targetBlockExactMethod = Player.class.getMethod("getTargetBlockExact", int.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:610", t);
            targetBlockExactMethod = null;
        }
        targetBlockResolved = true;
    }

    /**
     * 取玩家准星指向的方块。
     * 1.13+ 优先用 getTargetBlockExact（语义更明确，也不会受透明方块集合影响）；
     * 1.8-1.12 回退到旧版 getTargetBlock。
     */
    public static Block getTargetBlock(Player player, int maxDistance) {
        if (player == null) {
            return null;
        }
        resolveTargetBlock();
        if (targetBlockExactMethod != null) {
            try {
                Object value = targetBlockExactMethod.invoke(player, maxDistance);
                if (value instanceof Block) {
                    return (Block) value;
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:632", t);
                // 继续走旧 API
            }
        }
        try {
            return player.getTargetBlock(java.util.Collections.<Material>emptySet(), maxDistance);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:638", t);
            return null;
        }
    }

    /** 设置物品是否不可破坏 */
    public static void setUnbreakable(ItemMeta meta, boolean value) {
        if (meta == null) {
            return;
        }
        resolveUnbreakable();
        if (unbreakableSetMethod != null) {
            try {
                unbreakableSetMethod.invoke(meta, Boolean.valueOf(value));
                return;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:653", t);
                // 方法存在但实现不兼容时继续走 Spigot 接口
            }
        }
        try {
            meta.spigot().setUnbreakable(value);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:659", t);
            // 忽略
        }
    }

    /** 读取物品是否不可破坏 */
    public static boolean isUnbreakable(ItemMeta meta) {
        if (meta == null) {
            return false;
        }
        resolveUnbreakable();
        if (unbreakableGetMethod != null) {
            try {
                Object result = unbreakableGetMethod.invoke(meta);
                return result instanceof Boolean && (Boolean) result;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:674", t);
                // 方法存在但实现不兼容时继续走 Spigot 接口
            }
        }
        try {
            return meta.spigot().isUnbreakable();
        } catch (Throwable t2) {
            return false;
        }
    }

    private static synchronized void resolveUnbreakable() {
        if (unbreakableResolved) {
            return;
        }
        try {
            unbreakableSetMethod = ItemMeta.class.getMethod("setUnbreakable", boolean.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:691", t);
            unbreakableSetMethod = null;
        }
        try {
            unbreakableGetMethod = ItemMeta.class.getMethod("isUnbreakable");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:696", t);
            unbreakableGetMethod = null;
        }
        unbreakableResolved = true;
    }

    /** 读取自定义模型数据，没有则返回 -1 */
    public static int getCustomModelData(ItemMeta meta) {
        if (meta == null) {
            return -1;
        }
        resolveCustomModel();
        if (customModelGet == null) {
            return -1;
        }
        try {
            Object result = customModelGet.invoke(meta);
            return result instanceof Integer ? (Integer) result : -1;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:714", t);
            return -1;
        }
    }

    /** 设置自定义模型数据（1.14+） */
    public static void setCustomModelData(ItemMeta meta, int value) {
        if (meta == null || value <= 0) {
            return;
        }
        resolveCustomModel();
        if (customModelSet == null) {
            return;
        }
        try {
            customModelSet.invoke(meta, Integer.valueOf(value));
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:730", t);
            // 低版本没有这个功能
        }
    }

    private static synchronized void resolveCustomModel() {
        if (customModelResolved) {
            return;
        }
        try {
            customModelSet = ItemMeta.class.getMethod("setCustomModelData", Integer.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:741", t);
            try {
                customModelSet = ItemMeta.class.getMethod("setCustomModelData", int.class);
            } catch (Throwable t2) {
                customModelSet = null;
            }
        }
        try {
            customModelGet = ItemMeta.class.getMethod("getCustomModelData");
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:750", t);
            customModelGet = null;
        }
        customModelResolved = true;
    }

    /**
     * 设置头颅拥有者。
     * 1.8 没有 setOwningPlayer，只能退回已弃用的 setOwner(String)；
     * 这里显式忽略弃用告警，保证全量 -Xlint:all 编译零告警。
     */
    @SuppressWarnings("deprecation")
    public static void setSkullOwner(SkullMeta meta, String owner) {
        if (meta == null || owner == null || owner.isEmpty()) {
            return;
        }
        resolveSkullOwner();
        if (skullOwnerSetMethod != null) {
            try {
                skullOwnerSetMethod.invoke(meta, Bukkit.getOfflinePlayer(owner));
                return;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:771", t);
                // 方法存在但实现不兼容时继续走旧 API
            }
        }
        try {
            meta.setOwner(owner);
        } catch (Throwable t2) {
            // 忽略
        }
    }

    private static synchronized void resolveSkullOwner() {
        if (skullOwnerResolved) {
            return;
        }
        try {
            skullOwnerSetMethod = SkullMeta.class.getMethod("setOwningPlayer", org.bukkit.OfflinePlayer.class);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:788", t);
            skullOwnerSetMethod = null;
        }
        skullOwnerResolved = true;
    }

    /** 判断物品是否为空。直接检查材质与数量，避免高频 GUI/点击路径每次都做一次反射查找。 */
    public static boolean isEmpty(ItemStack item) {
        if (item == null) {
            return true;
        }
        try {
            return item.getType() == Material.AIR || item.getAmount() <= 0;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:801", t);
            return true;
        }
    }

    /** 安全地解析附魔名，兼容 1.8 与 1.13+ 的改名 */
    public static Enchantment getEnchantment(String name) {
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        String key = name.trim().toUpperCase(Locale.ROOT);
        Object cached = ENCHANTMENT_CACHE.get(key);
        if (cached != null) {
            return cached == NONE ? null : (Enchantment) cached;
        }
        Enchantment enchantment = resolveEnchantment(key);
        // 自动附魔每次开箱最多调用几十次，缓存后避免重复反射和字符串映射
        ENCHANTMENT_CACHE.put(key, enchantment == null ? NONE : enchantment);
        return enchantment;
    }

    private static Enchantment resolveEnchantment(String key) {
        Enchantment enchantment = Enchantment.getByName(key);
        if (enchantment != null) {
            return enchantment;
        }
        String mapped = EnchantmentCompat.toModern(key);
        enchantment = Enchantment.getByName(mapped);
        if (enchantment != null) {
            return enchantment;
        }
        mapped = EnchantmentCompat.toLegacy(key);
        enchantment = Enchantment.getByName(mapped);
        if (enchantment != null) {
            return enchantment;
        }
        // 1.13+ 通过 NamespacedKey 查找
        try {
            Class<?> keyClass = Class.forName("org.bukkit.NamespacedKey");
            Method minecraft = keyClass.getMethod("minecraft", String.class);
            Object namespacedKey = minecraft.invoke(null, key.toLowerCase(Locale.ROOT));
            Method getByKey = Enchantment.class.getMethod("getByKey", keyClass);
            return (Enchantment) getByKey.invoke(null, namespacedKey);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:844", t);
            return null;
        }
    }

    /** 当前是否支持 BossBar */
    public static boolean hasBossBar() {
        int state = bossBarState;
        if (state != 0) {
            return state == 1;
        }
        synchronized (Compat.class) {
            state = bossBarState;
            if (state != 0) {
                return state == 1;
            }
            boolean available;
            try {
                Class.forName("org.bukkit.boss.BossBar");
                available = minorVersion >= 9;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Compat.java:864", t);
                available = false;
            }
            bossBarState = available ? 1 : 2;
            return available;
        }
    }

    /**
     * 附魔名兼容表。
     * 1.13 把很多附魔从「DAMAGE_ALL」这种名字改成了「SHARPNESS」这种名字。
     */
    public static final class EnchantmentCompat {

        private static final Map<String, String> OLD_TO_NEW = new HashMap<String, String>();
        private static final Map<String, String> NEW_TO_OLD = new HashMap<String, String>();

        static {
            pair("DAMAGE_ALL", "SHARPNESS");
            pair("DAMAGE_UNDEAD", "SMITE");
            pair("DAMAGE_ARTHROPODS", "BANE_OF_ARTHROPODS");
            pair("PROTECTION_ENVIRONMENTAL", "PROTECTION");
            pair("PROTECTION_FIRE", "FIRE_PROTECTION");
            pair("PROTECTION_FALL", "FEATHER_FALLING");
            pair("PROTECTION_EXPLOSIONS", "BLAST_PROTECTION");
            pair("PROTECTION_PROJECTILE", "PROJECTILE_PROTECTION");
            pair("OXYGEN", "RESPIRATION");
            pair("WATER_WORKER", "AQUA_AFFINITY");
            pair("DIG_SPEED", "EFFICIENCY");
            pair("DURABILITY", "UNBREAKING");
            pair("LOOT_BONUS_MOBS", "LOOTING");
            pair("LOOT_BONUS_BLOCKS", "FORTUNE");
            pair("ARROW_DAMAGE", "POWER");
            pair("ARROW_KNOCKBACK", "PUNCH");
            pair("ARROW_FIRE", "FLAME");
            pair("ARROW_INFINITE", "INFINITY");
            pair("SWEEPING", "SWEEPING_EDGE");
            pair("LUCK", "LUCK_OF_THE_SEA");
            pair("DEPTH_STRIDER", "DEPTH_STRIDER");
            pair("FROST_WALKER", "FROST_WALKER");
            pair("BINDING_CURSE", "BINDING_CURSE");
            pair("VANISHING_CURSE", "VANISHING_CURSE");
            pair("MENDING", "MENDING");
        }

        private static void pair(String oldName, String newName) {
            OLD_TO_NEW.put(oldName, newName);
            NEW_TO_OLD.put(newName, oldName);
        }

        private EnchantmentCompat() {
        }

        public static String toModern(String name) {
            String value = OLD_TO_NEW.get(name);
            return value == null ? name : value;
        }

        public static String toLegacy(String name) {
            String value = NEW_TO_OLD.get(name);
            return value == null ? name : value;
        }
    }
}
