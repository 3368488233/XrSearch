package com.xrsearch.config;

import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.ProgressColor;
import com.xrsearch.util.Text;
import com.xrsearch.search.SearchPoint;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.bukkit.entity.Player;

/**
 * 配置读取类。
 * <p>
 * 把 config.yml 里的内容一次性读进内存，避免每次搜刮都去读文件。
 * 所有配置项都带默认值，即使管理员删掉某一项也不会报错。
 */
public final class Settings {

    /** 旧版单档迁移只提示一次，避免每次 /xrs reload 都刷同一条 INFO。 */
    private static volatile boolean legacySlotProgressNotified = false;

    private final JavaPlugin plugin;
    /** 异步重载时传入的独立配置快照，避免在工作线程调用 JavaPlugin.reloadConfig / getConfig。 */
    private FileConfiguration providedConfig;

    /** 配置文件结构版本；旧文件缺少该键时为 1，按兼容默认值读取。 */
    public int configVersion = 1;

    // 通用
    public boolean debug = false;
    public long saveInterval = 300L;

    // 搜刮
    public long defaultSearchMillis = 3000L;
    public int revealInterval = 8;
    public boolean requireEmptyHand = false;
    public boolean sneakToLoot = false;
    public double cancelMoveDistance = 1.5D;
    public boolean cancelOnDamage = true;
    public double cancelDamageThreshold = 0.5D;
    public boolean autoCollect = false;
    public String closeAction = "LOSE";
    public String progressDisplay = "BOSSBAR";
    public String barSymbol = "|";
    public int barLength = 20;
    public String barFilledColor = "&a";
    public String barEmptyColor = "&7";
    public boolean breakBlockAfterLoot = false;
    public final Map<String, String> sounds = new HashMap<String, String>();
    public boolean particlesEnabled = true;
    public String revealParticle = "CRIT_MAGIC";
    public String finishParticle = "FIREWORKS_SPARK";
    public final Set<Material> allowedBlocks = new HashSet<Material>();
    /** 品质驱动刷新速度：稀有度 -> 时间倍数 */
    public final Map<String, Double> qualitySpeeds = new LinkedHashMap<String, Double>();
    /** 权限加速：权限节点 -> 速度倍数（1.1 = 110%） */
    public final Map<String, Double> speedPermissions = new LinkedHashMap<String, Double>();
    /** 战利品摆放：RANDOM（随机散布）/ SEQUENTIAL（从左上角顺排） */
    public String slotPlacement = "RANDOM";
    /** 揭示顺序：LEFT_TO_RIGHT / TOP_TO_BOTTOM / RANDOM（只影响逐格亮起的顺序） */
    public String revealOrder = "LEFT_TO_RIGHT";
    /** 未揭示格子的占位物品 */
    public String searchingMaterial = "WHITE_STAINED_GLASS_PANE";
    /**
     * 占位玻璃形态：PANE（玻璃板，默认）/ BLOCK（玻璃块）/ AUTO（按材质后缀）。
     * 只影响玻璃材质；颜色仍由 searchingMaterial / slot-progress.background 决定。
     */
    public String placeholderShape = "PANE";
    public String searchingName = "&f搜索中";
    public int searchingModelData = 0;
    /** 是否只给“当前正在搜索的那一格”显示 1-99% 的格内进度数字。 */
    public boolean slotProgressEnabled = true;
    /** 基础底色，接受颜色名或染色玻璃材质名。 */
    public String slotProgressBackground = "GREEN_STAINED_GLASS_PANE";
    /** 进度达到某个百分比后切换的底色；按 percent 升序保存。 */
    public final List<SlotProgressThreshold> slotProgressThresholds = new ArrayList<SlotProgressThreshold>();

    // 保护
    public boolean protectExplosion = true;
    public boolean protectPiston = true;
    public boolean protectHopper = true;
    public boolean protectLiquid = true;
    public boolean protectFire = true;
    public boolean protectBlockPlace = true;
    public boolean adminBreak = true;

    // 存储
    public String storageType = "H2";
    public String h2File = "xrsearch";
    public String mysqlHost = "127.0.0.1";
    public int mysqlPort = 3306;
    public String mysqlDatabase = "minecraft";
    public String mysqlUsername = "root";
    public String mysqlPassword = "";
    public String mysqlPrefix = "xrsearch_";
    public boolean mysqlSsl = false;
    /** MySQL 连接时区（JDBC serverTimezone），默认 Asia/Shanghai 兼容存量数据。 */
    public String mysqlServerTimezone = "Asia/Shanghai";
    public int mysqlPoolSize = 4;

    // 经济
    public boolean economyEnabled = true;

    // 挂钩
    public boolean placeholderEnabled = true;
    public boolean itemsAdderHook = true;
    public boolean craftEngineHook = true;
    public boolean worldGuardHook = true;
    /** ItemsAdder 自定义方块 ID -> 战利品表（自动绑定） */
    public final Map<String, String> itemsAdderAutoLink = new LinkedHashMap<String, String>();
    /** CraftEngine 自定义方块 ID -> 战利品表（自动绑定） */
    public final Map<String, String> craftEngineAutoLink = new LinkedHashMap<String, String>();

    // 网页编辑器
    public boolean webEditorEnabled = false;
    public String webEditorBind = "127.0.0.1";
    public int webEditorPort = 8765;
    public String webEditorToken = "";
    public boolean webEditorAllowRemote = false;
    /** 对外展示的访问地址；留空时按 bind/port 自动拼 */
    public String webEditorPublicUrl = "";

    // 全局奖池
    public boolean globalLootEnabled = false;
    public final List<String> globalLootTables = new ArrayList<String>();

    public Settings(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public Settings(JavaPlugin plugin, FileConfiguration config) {
        this.plugin = plugin;
        this.providedConfig = config;
    }

    /** 取字符串并回退默认值，防止 YAML 显式写 null 时在上层触发空指针。 */
    private static String text(FileConfiguration config, String path, String fallback) {
        String value = config.getString(path);
        return value == null ? fallback : value;
    }

    /** 读取并校验枚举式字符串，非法值回退默认值。 */
    private static String upper(FileConfiguration config, String path, String fallback) {
        return text(config, path, fallback).toUpperCase(Locale.ROOT);
    }

    /** 限制管理员配置里的超长字符串，避免网页地址/音效路径等占满内存。 */
    private static String limit(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static void putIfMissing(Map<String, String> target, String key, String value) {
        if (!target.containsKey(key)) {
            target.put(key, value);
        }
    }

    /**
     * 读取 CE/IA 自动绑定表。
     * 这些映射会在每次右键时查询，必须限制条目数与字符串长度，避免错误配置把内存和反射查询拖慢。
     */
    private void loadAutoLink(ConfigurationSection section, Map<String, String> target, String label) {
        if (section == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : section.getValues(false).entrySet()) {
            if (target.size() >= 256) {
                plugin.getLogger().warning(label + " 自动绑定超过 256 条，后续条目已忽略。");
                break;
            }
            String key = entry.getKey() == null ? "" : entry.getKey().trim().toLowerCase(Locale.ROOT);
            Object rawValue = entry.getValue();
            if (key.isEmpty() || key.length() > 128
                    || rawValue == null || rawValue instanceof Map || rawValue instanceof List) {
                continue;
            }
            String value = String.valueOf(rawValue).trim();
            if (value.isEmpty() || value.length() > SearchPoint.MAX_TABLE_SPEC_LENGTH) {
                continue;
            }
            value = SearchPoint.canonicalTable(value);
            if (value.isEmpty()) {
                continue;
            }
            target.put(key, value);
        }
    }

    /**
     * 判断当前阈值是否正好是 1.5.19 及更早版本的出厂默认值：
     * 只有一个 20% 的浅蓝档。用于升级时无损迁移到四档。
     */
    private boolean isLegacySingleThreshold() {
        if (slotProgressThresholds.size() != 1) {
            return false;
        }
        SlotProgressThreshold only = slotProgressThresholds.get(0);
        return only.percent == 20
                && "LIGHT_BLUE".equals(ProgressColor.normalize(only.background));
    }

    private void addSlotProgressThreshold(int percent, String background) {
        for (SlotProgressThreshold existing : slotProgressThresholds) {
            if (existing.percent == percent) {
                return;
            }
        }
        slotProgressThresholds.add(new SlotProgressThreshold(percent, background));
    }

    /**
     * 读取格内进度换色阈值，兼容新版列表、旧版映射和字符串列表。
     * 解析失败只跳过对应项，不影响搜刮主流程。
     */
    private void loadSlotProgressThresholds(ConfigurationSection section) {
        if (section == null) {
            return;
        }
        Object raw = section.get("thresholds");
        if (raw == null) {
            return;
        }
        if (raw instanceof ConfigurationSection) {
            ConfigurationSection thresholdSection = (ConfigurationSection) raw;
            for (String key : thresholdSection.getKeys(false)) {
                if (slotProgressThresholds.size() >= 8) {
                    return;
                }
                addLoadedSlotProgressThreshold(key, thresholdSection.get(key));
            }
            return;
        }
        if (raw instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
                if (slotProgressThresholds.size() >= 8) {
                    return;
                }
                addLoadedSlotProgressThreshold(entry.getKey(), entry.getValue());
            }
            return;
        }
        if (!(raw instanceof List)) {
            plugin.getLogger().warning("search.slot-progress.thresholds 必须是列表或百分比映射，已忽略该项。");
            return;
        }
        for (Object element : (List<?>) raw) {
            if (slotProgressThresholds.size() >= 8) {
                return;
            }
            if (element instanceof Map) {
                Map<?, ?> map = (Map<?, ?>) element;
                if (map.containsKey("percent")) {
                    addLoadedSlotProgressThreshold(map.get("percent"), map.get("background"));
                } else if (map.size() == 1) {
                    Map.Entry<?, ?> entry = map.entrySet().iterator().next();
                    addLoadedSlotProgressThreshold(entry.getKey(), entry.getValue());
                }
            } else if (element instanceof String) {
                String text = ((String) element).trim();
                int separator = text.indexOf(':');
                if (separator < 0) {
                    separator = text.indexOf('=');
                }
                if (separator > 0 && separator + 1 < text.length()) {
                    addLoadedSlotProgressThreshold(text.substring(0, separator).trim(),
                            text.substring(separator + 1).trim());
                }
            } else if (element instanceof ConfigurationSection) {
                ConfigurationSection entry = (ConfigurationSection) element;
                addLoadedSlotProgressThreshold(entry.get("percent"), entry.get("background"));
            }
        }
    }

    private void addLoadedSlotProgressThreshold(Object percentRaw, Object backgroundRaw) {
        int thresholdPercent = (int) Math.round(numberValue(percentRaw, -1.0D));
        if (thresholdPercent < 1 || thresholdPercent > 99) {
            return;
        }
        String thresholdBackground = limit(String.valueOf(backgroundRaw), 64).trim();
        if (!ProgressColor.isKnown(thresholdBackground)) {
            plugin.getLogger().warning("search.slot-progress.thresholds 里有无法识别的颜色，已跳过："
                    + thresholdBackground);
            return;
        }
        addSlotProgressThreshold(thresholdPercent, thresholdBackground);
    }

    /** 旧默认四档：25 浅蓝 / 50 黄 / 75 橙；用于一次性迁移底色，不覆盖自定义配置。 */
    private boolean isLegacyDefaultThresholds() {
        if (slotProgressThresholds.size() != 3) {
            return false;
        }
        int[] percents = {25, 50, 75};
        String[] colors = {"LIGHT_BLUE", "YELLOW", "ORANGE"};
        for (int i = 0; i < 3; i++) {
            SlotProgressThreshold threshold = slotProgressThresholds.get(i);
            if (threshold.percent != percents[i]
                    || !colors[i].equals(ProgressColor.normalize(threshold.background))) {
                return false;
            }
        }
        return true;
    }

    /** 返回某个进度值应使用的底色；阈值为空时使用基础底色。 */
    public String slotProgressBackground(int percent) {
        String result = slotProgressBackground;
        for (SlotProgressThreshold threshold : slotProgressThresholds) {
            if (percent >= threshold.percent) {
                result = threshold.background;
            } else {
                break;
            }
        }
        return result;
    }

    /** 单个进度底色阈值。配置解析后按 percent 升序，最多 8 条。 */
    public static final class SlotProgressThreshold {
        public final int percent;
        public final String background;

        private SlotProgressThreshold(int percent, String background) {
            this.percent = percent;
            this.background = background;
        }
    }

    private static double numberValue(Object value, double fallback) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value != null) {
            try {
                return Double.parseDouble(String.valueOf(value).trim());
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/config/Settings.java:353", t);
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * 把 YAML 的嵌套节按“.”拼回完整键。
     * Bukkit 会把 permission 节点 xrsearch.speed.10 解析成三层节；
     * 直接 getKeys 只能看到 xrsearch，导致速度权限永远不生效。
     */
    private static void flattenNumeric(ConfigurationSection section, String prefix,
                                       Map<String, Double> target, int depth) {
        if (section == null || depth > 12 || target.size() >= 256) {
            return;
        }
        for (Map.Entry<String, Object> entry : section.getValues(false).entrySet()) {
            String key = entry.getKey();
            if (key == null || key.isEmpty()) {
                continue;
            }
            String fullKey = prefix.isEmpty() ? key : prefix + "." + key;
            Object value = entry.getValue();
            if (value instanceof ConfigurationSection) {
                flattenNumeric((ConfigurationSection) value, fullKey, target, depth + 1);
            } else {
                target.put(fullKey, numberValue(value, 1.0D));
            }
        }
    }

    /** 从 config.yml 读取全部配置 */
    public void load() {
        FileConfiguration config = providedConfig != null ? providedConfig : plugin.getConfig();

        configVersion = Math.max(1, config.getInt("config-version", 1));
        if (configVersion < 2) {
            // 1.5.40 没有破坏性字段变更；旧配置直接按新默认值读取即可，
            // 不回写文件，避免 Bukkit 保存时丢掉管理员注释。
            plugin.getLogger().info("检测到旧版 config.yml（config-version=" + configVersion
                    + "），已按 1.5.40 兼容默认值读取；如需新键可参考默认配置手动补充。");
        }

        debug = config.getBoolean("general.debug", false);
        saveInterval = Math.max(30L, Math.min(86400L, config.getLong("general.save-interval", 300L)));

        defaultSearchMillis = (long) (clamp(config.getDouble("search.default-time", 3.0D),
                0.0D, 86400.0D) * 1000.0D);
        revealInterval = Math.max(1, Math.min(200, config.getInt("search.reveal-interval", 8)));
        qualitySpeeds.clear();
        ConfigurationSection qualitySection = config.getConfigurationSection("search.quality-speeds");
        if (qualitySection != null) {
            Map<String, Double> flattened = new LinkedHashMap<String, Double>();
            flattenNumeric(qualitySection, "", flattened, 0);
            for (Map.Entry<String, Double> entry : flattened.entrySet()) {
                if (qualitySpeeds.size() >= 128) {
                    break;
                }
                String qualityKey = entry.getKey() == null ? ""
                        : entry.getKey().trim().toUpperCase(Locale.ROOT);
                if (qualityKey.isEmpty() || qualityKey.length() > 64) {
                    continue;
                }
                qualitySpeeds.put(qualityKey, clamp(entry.getValue(), 0.1D, 100.0D));
            }
        }
        speedPermissions.clear();
        ConfigurationSection speedSection = config.getConfigurationSection("search.speed-permissions");
        if (speedSection != null) {
            // Bukkit 的 YAML 路径用“.”分隔；权限节点本身也含“.”，逐键 getDouble 会读错。
            Map<String, Double> flattened = new LinkedHashMap<String, Double>();
            flattenNumeric(speedSection, "", flattened, 0);
            for (Map.Entry<String, Double> entry : flattened.entrySet()) {
                if (speedPermissions.size() >= 128) {
                    break;
                }
                String permission = entry.getKey() == null ? "" : entry.getKey().trim();
                if (permission.isEmpty() || permission.length() > 128) {
                    continue;
                }
                speedPermissions.put(permission, clamp(entry.getValue(), 0.1D, 100.0D));
            }
        }
        // 摆放与揭示顺序分离：PhatLoots-Advanced 的物品位置是随机散布的，
        // 逐格刷新只是时间顺序；如果两者绑在一起，默认就会从左到右顺排。
        slotPlacement = upper(config, "search.slot-placement", "RANDOM");
        if (!"RANDOM".equals(slotPlacement) && !"SEQUENTIAL".equals(slotPlacement)) {
            plugin.getLogger().warning("search.slot-placement 只支持 RANDOM/SEQUENTIAL，已回退为 RANDOM：" + slotPlacement);
            slotPlacement = "RANDOM";
        }
        revealOrder = upper(config, "search.reveal-order", "LEFT_TO_RIGHT");
        if (!"LEFT_TO_RIGHT".equals(revealOrder) && !"TOP_TO_BOTTOM".equals(revealOrder)
                && !"RANDOM".equals(revealOrder)) {
            plugin.getLogger().warning("search.reveal-order 只支持 LEFT_TO_RIGHT/TOP_TO_BOTTOM/RANDOM，已回退为 LEFT_TO_RIGHT：" + revealOrder);
            revealOrder = "LEFT_TO_RIGHT";
        }
        placeholderShape = upper(config, "search.placeholder-shape", "PANE");
        if (!"PANE".equals(placeholderShape) && !"BLOCK".equals(placeholderShape)
                && !"AUTO".equals(placeholderShape)) {
            plugin.getLogger().warning("search.placeholder-shape 只支持 PANE/BLOCK/AUTO，已回退为 PANE："
                    + placeholderShape);
            placeholderShape = "PANE";
        }
        ConfigurationSection searchingSection = config.getConfigurationSection("search.searching-item");
        if (searchingSection != null) {
            String configuredMaterial = limit(searchingSection.getString("material",
                    "WHITE_STAINED_GLASS_PANE"), 64).trim();
            searchingMaterial = configuredMaterial.isEmpty()
                    ? "WHITE_STAINED_GLASS_PANE" : configuredMaterial;
            String configuredSearchingName = searchingSection.getString("name");
            searchingName = configuredSearchingName == null ? "&f搜索中" : limit(configuredSearchingName, 128);
            searchingModelData = Math.max(0, Math.min(1000000,
                    searchingSection.getInt("custom-model-data", 0)));
        } else {
            // 热重载时管理员可能删掉整个 searching-item 节；不能继续沿用上一版材质/名称。
            searchingMaterial = "WHITE_STAINED_GLASS_PANE";
            searchingName = "&f搜索中";
            searchingModelData = 0;
        }
        // reload 时先清空旧阈值；否则管理员删掉某个阈值后，旧阈值会一直留在内存里，
        // 表现为“配置改了但游戏里不生效”。
        slotProgressThresholds.clear();
        ConfigurationSection slotProgressSection = config.getConfigurationSection("search.slot-progress");
        if (slotProgressSection == null) {
            slotProgressEnabled = true;
            slotProgressBackground = "GREEN_STAINED_GLASS_PANE";
            addSlotProgressThreshold(25, "LIGHT_BLUE_STAINED_GLASS_PANE");
            addSlotProgressThreshold(50, "YELLOW_STAINED_GLASS_PANE");
            addSlotProgressThreshold(75, "ORANGE_STAINED_GLASS_PANE");
        } else {
            slotProgressEnabled = slotProgressSection.getBoolean("enabled", true);
            slotProgressBackground = limit(slotProgressSection.getString("background",
                    "GREEN_STAINED_GLASS_PANE"), 64);
            if (!ProgressColor.isKnown(slotProgressBackground)) {
                plugin.getLogger().warning("search.slot-progress.background 不是可识别颜色，已回退为绿色："
                        + slotProgressBackground);
                slotProgressBackground = "GREEN_STAINED_GLASS_PANE";
            }
            // 1.5.6 兼容三种历史写法：
            //   1) 推荐的新写法：thresholds 为 - percent/background 列表
            //   2) 1.5.4 及更早的映射写法：thresholds: {20: LIGHT_BLUE_STAINED_GLASS_PANE}
            //   3) 手工写的字符串列表："20:LIGHT_BLUE_STAINED_GLASS_PANE"
            // 只读 getMapList 会静默忽略 2/3，导致管理员以为配了换色但游戏里永远只有浅灰玻璃。
            loadSlotProgressThresholds(slotProgressSection);
            // 旧服务器升级时可能已有 search.slot-progress 节，但没有 thresholds 键；
            // 此时不能悄悄丢掉 1.5.4 起的“20% 变浅蓝”默认行为。管理员显式写
            // thresholds: [] 仍然表示关闭换色，不会被这里覆盖。
            if (!slotProgressSection.isSet("thresholds")) {
                // 1.5.20 起默认四档形态；旧配置没有 thresholds 时也补齐，
                // 避免升级后仍停留在“只有灰/浅蓝两种玻璃”的旧观感。
                addSlotProgressThreshold(25, "LIGHT_BLUE_STAINED_GLASS_PANE");
                addSlotProgressThreshold(50, "YELLOW_STAINED_GLASS_PANE");
                addSlotProgressThreshold(75, "ORANGE_STAINED_GLASS_PANE");
            } else if (isLegacySingleThreshold()) {
                // 1.5.19 及更早的默认配置是“20% 切浅蓝”的单档。升级后如果原样保留，
                // 管理员会误以为四档没有生效。只在“恰好一档 20% 浅蓝”时迁移：
                // 保留管理员已经熟悉的 20% 首个变色点，再补齐 50%/75% 两档；
                // 其它显式配置一律尊重，不做任何增删。
                addSlotProgressThreshold(50, "YELLOW_STAINED_GLASS_PANE");
                addSlotProgressThreshold(75, "ORANGE_STAINED_GLASS_PANE");
                if (!legacySlotProgressNotified) {
                    legacySlotProgressNotified = true;
                    plugin.getLogger().info("检测到旧版默认单档进度配色（20% 浅蓝），已保留 20% 并补齐为四档："
                            + "20% 浅蓝 / 50% 黄色 / 75% 橙色。");
                }
            }
            Collections.sort(slotProgressThresholds, new Comparator<SlotProgressThreshold>() {
                @Override
                public int compare(SlotProgressThreshold left, SlotProgressThreshold right) {
                    return Integer.compare(left.percent, right.percent);
                }
            });
            // 1.5.40 起第一档改成白色：旧默认的浅灰玻璃板在灰色空槽上几乎看不出来，
            // 玩家会误以为只有蓝/黄/橙三档。只在“整组仍是旧默认四档”时迁移，
            // 管理员自定义过任何一档都不动。
            if (configVersion < 3
                    && "LIGHT_GRAY".equals(ProgressColor.normalize(slotProgressBackground))
                    && isLegacyDefaultThresholds()) {
                slotProgressBackground = "GREEN_STAINED_GLASS_PANE";
                if (!legacySlotProgressNotified) {
                    legacySlotProgressNotified = true;
                    plugin.getLogger().info("检测到旧版默认进度底色（浅灰），已升级为绿色；"
                            + "当前四档：绿 / 浅蓝 / 黄 / 橙。");
                }
            }
        }
        requireEmptyHand = config.getBoolean("search.require-empty-hand", false);
        sneakToLoot = config.getBoolean("search.sneak-to-loot", false);
        cancelMoveDistance = clamp(config.getDouble("search.cancel-on-move-distance", 1.5D),
                0.0D, 64.0D);
        cancelOnDamage = config.getBoolean("search.cancel-on-damage", true);
        cancelDamageThreshold = clamp(config.getDouble("search.cancel-damage-threshold", 0.5D),
                0.0D, 1000.0D);
        autoCollect = config.getBoolean("search.auto-collect", false);
        closeAction = upper(config, "search.close-action", "LOSE");
        if (!"AUTO".equals(closeAction) && !"DROP".equals(closeAction) && !"LOSE".equals(closeAction)) {
            plugin.getLogger().warning("search.close-action 只支持 AUTO/DROP/LOSE，已回退为 LOSE：" + closeAction);
            closeAction = "LOSE";
        }
        progressDisplay = upper(config, "search.progress-display", "BOSSBAR");
        if (!"BOSSBAR".equals(progressDisplay) && !"ACTIONBAR".equals(progressDisplay)
                && !"XP".equals(progressDisplay) && !"NONE".equals(progressDisplay)) {
            plugin.getLogger().warning("search.progress-display 只支持 BOSSBAR/ACTIONBAR/XP/NONE，已回退为 BOSSBAR：" + progressDisplay);
            progressDisplay = "BOSSBAR";
        }
        barSymbol = limit(text(config, "search.bar.symbol", "|"), 4);
        barLength = Math.max(1, Math.min(100, config.getInt("search.bar.length", 20)));
        barFilledColor = limit(text(config, "search.bar.filled-color", "&a"), 16);
        barEmptyColor = limit(text(config, "search.bar.empty-color", "&7"), 16);
        breakBlockAfterLoot = config.getBoolean("search.break-block-after-loot", false);

        sounds.clear();
        ConfigurationSection soundSection = config.getConfigurationSection("search.sounds");
        if (soundSection != null) {
            for (String key : soundSection.getKeys(false)) {
                if (sounds.size() >= 64) {
                    break;
                }
                String soundKey = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
                if (soundKey.isEmpty() || soundKey.length() > 64) {
                    continue;
                }
                String soundValue = soundSection.getString(key, "");
                sounds.put(soundKey, soundValue == null ? ""
                        : (soundValue.length() > 128 ? soundValue.substring(0, 128) : soundValue));
            }
        }
        if (sounds.isEmpty()) {
            sounds.put("start", "BLOCK_CHEST_OPEN");
            sounds.put("tick", "BLOCK_NOTE_BLOCK_HAT");
            sounds.put("reveal", "ENTITY_ITEM_PICKUP");
            sounds.put("finish", "ENTITY_PLAYER_LEVELUP");
            sounds.put("cancel", "ENTITY_VILLAGER_NO");
            sounds.put("fail", "BLOCK_CHEST_LOCKED");
            sounds.put("denied", "ENTITY_VILLAGER_NO");
        } else {
            // 管理员只写了部分音效时，缺失的键用默认值补齐；显式写成空字符串则保留静音。
            putIfMissing(sounds, "start", "BLOCK_CHEST_OPEN");
            putIfMissing(sounds, "tick", "BLOCK_NOTE_BLOCK_HAT");
            putIfMissing(sounds, "reveal", "ENTITY_ITEM_PICKUP");
            putIfMissing(sounds, "finish", "ENTITY_PLAYER_LEVELUP");
            putIfMissing(sounds, "cancel", "ENTITY_VILLAGER_NO");
            putIfMissing(sounds, "fail", "BLOCK_CHEST_LOCKED");
            putIfMissing(sounds, "denied", "ENTITY_VILLAGER_NO");
        }

        particlesEnabled = config.getBoolean("search.particles.enabled", true);
        revealParticle = limit(text(config, "search.particles.reveal", "CRIT_MAGIC"), 128);
        finishParticle = limit(text(config, "search.particles.finish", "FIREWORKS_SPARK"), 128);

        allowedBlocks.clear();
        List<String> blockNames = config.getStringList("search.allowed-blocks");
        for (String name : blockNames) {
            if (allowedBlocks.size() >= 256) {
                break;
            }
            Material material = MaterialCompat.match(name);
            if (material != null && material != Material.AIR) {
                allowedBlocks.add(material);
            }
        }
        if (allowedBlocks.isEmpty()) {
            // 兜底：至少保证箱子能用
            allowedBlocks.add(MaterialCompat.firstOf("CHEST"));
        }

        protectExplosion = config.getBoolean("protection.explosion", true);
        protectPiston = config.getBoolean("protection.piston", true);
        protectHopper = config.getBoolean("protection.hopper", true);
        protectLiquid = config.getBoolean("protection.liquid", true);
        protectFire = config.getBoolean("protection.fire", true);
        protectBlockPlace = config.getBoolean("protection.block-place", true);
        adminBreak = config.getBoolean("protection.admin-break", true);

        storageType = upper(config, "storage.type", "H2");
        // 兼容旧文档/旧配置里的 MARIADB 写法：驱动和 SQL 与 MYSQL 完全同一套，
        // 不能因为一个别名把整台服悄悄退回 H2。
        if ("MARIADB".equals(storageType)) {
            storageType = "MYSQL";
        }
        if (!"YAML".equals(storageType) && !"H2".equals(storageType) && !"MYSQL".equals(storageType)) {
            // 非法存储类型不能静默回退 H2：那会在管理员不知情时创建/迁移错误的数据文件。
            // 抛出异常由启动/重载入口统一拒绝并保留旧配置。
            String message = "storage.type 配置非法: " + storageType
                    + "（只支持 YAML/H2/MYSQL，MARIADB 会按 MYSQL 处理）";
            plugin.getLogger().severe(message);
            throw new IllegalArgumentException(message);
        }
        h2File = text(config, "storage.h2.file", "xrsearch");
        if (!h2File.matches("[A-Za-z0-9_-]{1,64}")) {
            plugin.getLogger().warning("storage.h2.file 只允许字母数字下划线与短横线，已回退为 xrsearch");
            h2File = "xrsearch";
        }
        mysqlHost = limit(text(config, "storage.mysql.host", "127.0.0.1"), 255).trim();
        if (!mysqlHost.matches("[A-Za-z0-9_.:\\[\\]-]{1,255}")) {
            plugin.getLogger().warning("storage.mysql.host 含有不支持的字符，已回退为 127.0.0.1");
            mysqlHost = "127.0.0.1";
        }
        mysqlPort = Math.max(1, Math.min(65535, config.getInt("storage.mysql.port", 3306)));
        mysqlDatabase = limit(text(config, "storage.mysql.database", "minecraft"), 64).trim();
        if (!mysqlDatabase.matches("[A-Za-z0-9_$-]{1,64}")) {
            // 数据库名会直接拼进 JDBC URL；限制字符集，避免 ?/& 等字符改写连接参数。
            plugin.getLogger().warning("storage.mysql.database 只允许字母数字下划线美元符与短横线，已回退为 minecraft");
            mysqlDatabase = "minecraft";
        }
        mysqlUsername = limit(text(config, "storage.mysql.username", "root"), 128);
        mysqlPassword = limit(text(config, "storage.mysql.password", ""), 256);
        mysqlPrefix = config.getString("storage.mysql.table-prefix", "xrsearch_");
        if (mysqlPrefix == null || !mysqlPrefix.matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
            plugin.getLogger().warning("storage.mysql.table-prefix 不合法，已回退为 xrsearch_");
            mysqlPrefix = "xrsearch_";
        }
        mysqlSsl = config.getBoolean("storage.mysql.use-ssl", false);
        mysqlServerTimezone = limit(text(config, "storage.mysql.server-timezone", "Asia/Shanghai"), 64).trim();
        if (!mysqlServerTimezone.matches("[A-Za-z0-9_+\\-/]{1,64}")) {
            plugin.getLogger().warning("storage.mysql.server-timezone 不合法，已回退为 Asia/Shanghai");
            mysqlServerTimezone = "Asia/Shanghai";
        }
        mysqlPoolSize = Math.max(1, Math.min(16, config.getInt("storage.mysql.pool-size", 4)));

        economyEnabled = config.getBoolean("economy.enabled", true);
        placeholderEnabled = config.getBoolean("hooks.placeholderapi", true);
        itemsAdderHook = config.getBoolean("hooks.itemsadder", true);
        craftEngineHook = config.getBoolean("hooks.craftengine", true);
        worldGuardHook = config.getBoolean("hooks.worldguard", true);
        itemsAdderAutoLink.clear();
        loadAutoLink(config.getConfigurationSection("hooks.itemsadder-auto-link"),
                itemsAdderAutoLink, "ItemsAdder");
        craftEngineAutoLink.clear();
        loadAutoLink(config.getConfigurationSection("hooks.craftengine-auto-link"),
                craftEngineAutoLink, "CraftEngine");

        webEditorEnabled = config.getBoolean("web-editor.enabled", false);
        webEditorBind = limit(text(config, "web-editor.bind", "127.0.0.1"), 128).trim();
        if (webEditorBind.isEmpty()) {
            webEditorBind = "127.0.0.1";
        }
        webEditorPort = Math.max(1, Math.min(65535, config.getInt("web-editor.port", 8765)));
        webEditorToken = limit(text(config, "web-editor.token", ""), 256).trim();
        webEditorAllowRemote = config.getBoolean("web-editor.allow-remote", false);
        webEditorPublicUrl = limit(text(config, "web-editor.public-url", ""), 512);

        globalLootEnabled = config.getBoolean("global-loot.enabled", false);
        globalLootTables.clear();
        Set<String> globalSeen = new HashSet<String>();
        for (String table : config.getStringList("global-loot.tables")) {
            if (globalLootTables.size() >= 128) {
                break;
            }
            String clean = table == null ? "" : table.trim();
            if (!clean.isEmpty() && clean.length() <= 64
                    && globalSeen.add(clean.toLowerCase(Locale.ROOT))) {
                globalLootTables.add(clean);
            }
        }
    }

    /** 读取某个音效名，没有则返回空串 */
    public String sound(String key) {
        String value = sounds.get(key.toLowerCase(Locale.ROOT));
        return value == null ? "" : value;
    }

    /** 判断某个方块能否被绑定为搜刮点 */
    public boolean isAllowedBlock(Material material) {
        return material != null && material != Material.AIR && allowedBlocks.contains(material);
    }

    /** 玩家当前权限对应的搜刮速度倍数（取最高值） */
    public double speedMultiplier(Player player) {
        double multiplier = 1.0D;
        if (player == null || speedPermissions.isEmpty()) {
            return multiplier;
        }
        for (Map.Entry<String, Double> entry : speedPermissions.entrySet()) {
            try {
                if (player.hasPermission(entry.getKey()) && entry.getValue() > multiplier) {
                    multiplier = entry.getValue();
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/config/Settings.java:733", t);
                // 忽略非法权限节点
            }
        }
        return multiplier;
    }

    /** 品质对应的时间倍数 */
    public double qualityMultiplier(String quality) {
        if (quality == null || qualitySpeeds.isEmpty()) {
            return 1.0D;
        }
        Double value = qualitySpeeds.get(quality.toUpperCase(Locale.ROOT));
        return value == null || value.isNaN() || value.isInfinite()
                ? 1.0D : Math.max(0.1D, value);
    }

    private static double clamp(double value, double min, double max) {
        // YAML 允许 .nan/.inf；直接 Math.max/min 会把 NaN 传进概率、金额和倍率，
        // 统一按最低值处理，保证配置写错时行为可预测。
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    public void debug(String message) {
        if (debug) {
            plugin.getLogger().info("[调试] " + Text.strip(message));
        }
    }
}
