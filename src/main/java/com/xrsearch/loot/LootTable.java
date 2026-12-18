package com.xrsearch.loot;

import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.util.FileUtil;
import com.xrsearch.util.Text;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import com.xrsearch.util.ItemUtil;
import org.bukkit.entity.Player;

/**
 * 战利品表。
 * <p>
 * 一个战利品表对应 loot/ 目录下的一个 yml 文件，
 * 可以绑定到任意数量的搜刮点上，也可以被 spill 与命令发奖引用。
 */
public class LootTable {

    /**
     * 单表条目上限。极端配置把几万条塞进一张表时，权重重算与编辑器滚动都会明显卡主线程；
     * 512 条已经足够覆盖正常玩法，超出部分在加载和 GUI 添加时直接丢弃。
     */
    public static final int MAX_ENTRIES = 512;

    /** 表名（文件名，不含扩展名）；改名后编辑器/网页线程需要立即看到 */
    private volatile String name = "";
    /** 显示名（带颜色代码）；编辑器改名后搜索线程需要立即看到 */
    private volatile String displayName = "&f战利品箱";
    /** 显示名的上色/去色缓存：GUI 每件战利品都要取一次，避免反复跑颜色正则。
     *  源值与结果封装在同一个不可变对象里，避免两个 volatile 字段交叉赋值后读到错配缓存。 */
    private volatile NameCache coloredNameCache;
    private volatile NameCache plainNameCache;

    /** 不可变的显示名缓存项 */
    private static final class NameCache {
        private final String source;
        private final String value;

        private NameCache(String source, String value) {
            this.source = source;
            this.value = value;
        }
    }
    /** 是否启用 */
    private volatile boolean enabled = true;
    /** 重置时间（毫秒），-1 表示永不重置 */
    private volatile long resetMillis = 300000L;
    /** 是否全局共享（true = 全服一份，false = 每位玩家独立） */
    private volatile boolean global = false;
    /** 是否自动拾取（搜到直接进背包） */
    private volatile boolean autoLoot = false;
    /** 是否按稀有度自动命名 */
    private volatile boolean autoName = false;
    /** 搜完是否破坏方块 */
    private volatile boolean breakBlock = false;
    /** 重置时间是否向下取整到整点 */
    private volatile boolean roundDown = false;
    /** 开启花费（Vault 金币） */
    private volatile double cost = 0.0D;
    /** 每次搜刮最少生成几件 */
    private volatile int minRolls = 1;
    /** 每次搜刮最多生成几件 */
    private volatile int maxRolls = 1;
    /** 搜刮耗时（毫秒），-1 表示使用全局默认 */
    private volatile long searchMillis = -1L;
    /** 抽到子奖池的概率（0-100） */
    private volatile double collectionChance = 25.0D;
    /** 需要权限才能搜刮，空串表示不限制 */
    private volatile String permission = "";
    /** 开箱音效，空串表示使用全局默认 */
    private volatile String sound = "";
    /** 额外金钱奖励 */
    private volatile double money = 0.0D;
    /** 额外经验奖励 */
    private volatile int exp = 0;
    /** 战利品条目；读多写少，复制写列表避免 Folia 搜索线程与编辑器并发修改出错 */
    private final List<LootEntry> entries = new CopyOnWriteArrayList<LootEntry>();
    /** 子奖池（引用其他战利品表名） */
    private final List<String> collections = new CopyOnWriteArrayList<String>();
    /** 开箱时执行的控制台命令 */
    private final List<String> commands = new CopyOnWriteArrayList<String>();
    /** 发放战利品时发给玩家的消息（支持颜色与 %player%） */
    private final List<String> messages = new CopyOnWriteArrayList<String>();
    /** 开启条件 */
    private final List<String> conditions = new CopyOnWriteArrayList<String>();
    /** 本表专用的品质速度覆盖：稀有度 -> 倍数；同步 Map 保留配置顺序 */
    private final Map<String, Double> qualitySpeeds =
            java.util.Collections.synchronizedMap(new LinkedHashMap<String, Double>());

    public LootTable() {
    }

    public LootTable(String name) {
        this.name = name;
        this.displayName = "&f" + name;
    }

    // ============================================================
    //  读取 / 保存
    // ============================================================

    /** 从 yml 文件读取 */
    public static LootTable load(File file) {
        return load(file, null);
    }

    /**
     * 从文件加载战利品表。
     *
     * @param forcedName 非空时强制使用该表名（网页保存校验用临时文件名，必须按目标表名校验自引用）
     */
    public static LootTable load(File file, String forcedName) {
        String fileName = file.getName();
        String tableName = forcedName == null || forcedName.trim().isEmpty()
                ? (fileName.endsWith(".yml")
                        ? fileName.substring(0, fileName.length() - 4)
                        : fileName)
                : forcedName.trim();
        if (file.length() == 0L) {
            // 0 字节绝大多数是磁盘写入被截断。首次启动时没有“旧表”可保留，
            // 若在这里放行，运行时就会多出一张永久空表，搜刮只会提示“没有战利品”。
            // 明确拒绝，让 LootManager 记录文件名并让管理员修复，而不是静默吞掉。
            throw new IllegalArgumentException("YAML 文件为空（可能被截断）: " + fileName);
        }
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(file);
        if (configuration.getKeys(false).isEmpty()) {
            // Bukkit 对坏 YAML 只打日志并返回空配置；这里主动失败，让 LootManager 保留旧表。
            throw new IllegalArgumentException("YAML 为空或格式错误: " + fileName);
        }
        LootTable table = new LootTable(tableName);
        String loadedDisplayName = configuration.getString("display-name", "&f" + tableName);
        table.displayName = loadedDisplayName == null ? "&f" + tableName
                : (loadedDisplayName.length() > 256 ? loadedDisplayName.substring(0, 256) : loadedDisplayName);
        table.enabled = configuration.getBoolean("enabled", true);
        table.setResetMillis(Text.parseDuration(configuration.getString("reset-time", "5m"), 300000L));
        table.global = configuration.getBoolean("global", false);
        table.autoLoot = configuration.getBoolean("auto-loot", false);
        table.autoName = configuration.getBoolean("auto-name", false);
        table.breakBlock = configuration.getBoolean("break-block", false);
        table.roundDown = configuration.getBoolean("round-down", false);
        table.cost = clamp(configuration.getDouble("cost", 0.0D), 0.0D, RollResult.MAX_MONEY);
        table.minRolls = Math.min(45, Math.max(1, configuration.getInt("min-rolls", 1)));
        table.maxRolls = Math.min(45, Math.max(table.minRolls,
                configuration.getInt("max-rolls", table.minRolls)));
        table.setSearchMillis(Text.parseDuration(configuration.getString("search-time", "-1"), -1L));
        table.collectionChance = clamp(configuration.getDouble("collection-chance", 25.0D), 0.0D, 100.0D);
        table.setPermission(configuration.getString("permission", ""));
        String sound = configuration.getString("sound", "");
        table.sound = sound == null ? "" : (sound.length() > 128 ? sound.substring(0, 128) : sound);
        table.money = clamp(configuration.getDouble("money", 0.0D), 0.0D, RollResult.MAX_MONEY);
        table.exp = Math.max(0, Math.min(1000000, configuration.getInt("exp", 0)));

        if (configuration.contains("entries") && !configuration.isList("entries")) {
            throw new IllegalArgumentException("entries 不是列表: " + fileName);
        }
        List<Map<?, ?>> entryMaps = configuration.getMapList("entries");
        List<?> rawEntries = configuration.getList("entries");
        if (rawEntries != null) {
            // getMapList 会静默丢掉非 Map 元素；混合列表不能让坏条目无声消失，
            // 否则管理员以为配置生效、实际少了一条奖励。整表拒绝加载并指出位置。
            for (int index = 0; index < rawEntries.size(); index++) {
                if (!(rawEntries.get(index) instanceof Map)) {
                    throw new IllegalArgumentException("entries 第 " + (index + 1)
                            + " 项不是键值对: " + fileName);
                }
            }
        }
        if (rawEntries != null && !rawEntries.isEmpty() && entryMaps.isEmpty()) {
            throw new IllegalArgumentException("entries 元素不是键值对: " + fileName);
        }
        if (entryMaps.size() > MAX_ENTRIES) {
            org.bukkit.Bukkit.getLogger().warning("战利品表 " + tableName + " 的 entries 超过上限 "
                    + MAX_ENTRIES + " 条，后续条目已忽略。");
        }
        for (Map<?, ?> map : entryMaps) {
            if (table.entries.size() >= MAX_ENTRIES) {
                break;
            }
            try {
                LootEntry lootEntry = LootEntry.deserialize(map);
                if (lootEntry != null && !lootEntry.isEmpty()) {
                    table.entries.add(lootEntry);
                }
            } catch (Throwable exception) {
                // 单条奖励写坏时跳过它，不能让整张表加载失败。
                org.bukkit.Bukkit.getLogger().warning("战利品表 " + tableName
                        + " 的第 " + (table.entries.size() + 1) + " 条奖励无法读取: "
                        + exception.getMessage());
            }
        }

        if (!entryMaps.isEmpty() && table.entries.isEmpty()) {
            // 有条目但全部解析失败时，不能让整张表以“空表”上线；
            // 抛给 LootManager 保留上一版内存表，管理员修好 YAML 后再重载。
            throw new IllegalArgumentException("entries 全部无法读取: " + fileName);
        }

        table.collections.addAll(cleanStrings(configuration.getStringList("collections"),
                tableName, true, true, 64, 64));
        table.commands.addAll(cleanStrings(configuration.getStringList("commands"),
                "", false, false, RollResult.MAX_COMMANDS, 8192));
        table.messages.addAll(cleanStrings(configuration.getStringList("messages"),
                "", false, false, RollResult.MAX_MESSAGES, 4096));
        table.conditions.addAll(cleanStrings(configuration.getStringList("conditions"),
                "", false, false, 128, 512));
        ConfigurationSection qualitySection = configuration.getConfigurationSection("quality-speeds");
        if (qualitySection != null) {
            // 品质名可能包含“.”；Bukkit 会把它拆成嵌套节，递归拼回完整键。
            Map<String, Double> flattened = new LinkedHashMap<String, Double>();
            flattenQuality(qualitySection, "", flattened, 0);
            for (Map.Entry<String, Double> entry : flattened.entrySet()) {
                if (table.qualitySpeeds.size() >= 128) {
                    break;
                }
                String qualityKey = entry.getKey() == null ? ""
                        : decodeQualityKey(entry.getKey().trim()).toUpperCase(Locale.ROOT);
                if (qualityKey.isEmpty() || qualityKey.length() > 64) {
                    continue;
                }
                table.qualitySpeeds.put(qualityKey, clamp(entry.getValue(), 0.1D, 100.0D));
            }
        }
        return table;
    }

    private static String encodeQualityKey(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("%", "%25").replace(".", "%2E");
    }

    private static String decodeQualityKey(String key) {
        if (key == null) {
            return "";
        }
        return key.replace("%2E", ".").replace("%25", "%");
    }

    private static void flattenQuality(ConfigurationSection section, String prefix,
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
                flattenQuality((ConfigurationSection) value, fullKey, target, depth + 1);
            } else if (value instanceof Number) {
                target.put(fullKey, ((Number) value).doubleValue());
            } else if (value != null) {
                try {
                    target.put(fullKey, Double.parseDouble(String.valueOf(value).trim()));
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootTable.java:269", t);
                    target.put(fullKey, 1.0D);
                }
            }
        }
    }

    /**
     * 保存到 yml 文件。同步旧入口仅保留给启动、测试与非服务器线程；服务器主线程/区域线程
     * 调用会立即抛 {@link IllegalStateException} 且不触碰文件，请改用
     * {@code LootManager.saveAsync(table, callback)} 或 {@code LootManager.save(table)}
     * 的非服务器线程路径。
     */
    public void save(File file) {
        ServerThreads.requireOffServerThread("LootTable.save(File)（请使用 LootManager.saveAsync）");
        try {
            FileUtil.saveYaml(snapshotConfig(), file);
        } catch (Throwable exception) {
            // 交给上层记录
            throw new RuntimeException("保存战利品表失败: " + name, exception);
        }
    }

    /**
     * P0-02：把当前表内容深拷贝为独立 YamlConfiguration 快照。
     * GUI 保存时在调用线程生成快照，后台线程只写盘；随后的编辑不会污染在途写入。
     */
    public YamlConfiguration snapshotConfig() {
        YamlConfiguration configuration = new YamlConfiguration();
        configuration.set("display-name", displayName);
        configuration.set("enabled", enabled);
        configuration.set("reset-time", Text.durationToConfig(resetMillis));
        configuration.set("global", global);
        configuration.set("auto-loot", autoLoot);
        configuration.set("auto-name", autoName);
        configuration.set("break-block", breakBlock);
        configuration.set("round-down", roundDown);
        configuration.set("cost", cost);
        configuration.set("min-rolls", minRolls);
        configuration.set("max-rolls", maxRolls);
        configuration.set("search-time", searchMillis < 0 ? "-1" : String.valueOf(searchMillis / 1000.0D));
        configuration.set("collection-chance", collectionChance);
        configuration.set("permission", permission);
        configuration.set("sound", sound);
        configuration.set("money", money);
        configuration.set("exp", exp);
        configuration.set("collections", new ArrayList<String>(collections));
        configuration.set("commands", new ArrayList<String>(commands));
        configuration.set("messages", new ArrayList<String>(messages));
        configuration.set("conditions", new ArrayList<String>(conditions));
        if (!qualitySpeeds.isEmpty()) {
            // 一次性写入整段 Map：逐键 set("quality-speeds." + key) 会在 key 含“.”时
            // 被拆成嵌套节点，重载后品质名变化。整段 Map 的键保持字面值。
            Map<String, Object> qualityMap = new LinkedHashMap<String, Object>();
            synchronized (qualitySpeeds) {
                for (Map.Entry<String, Double> entry : qualitySpeeds.entrySet()) {
                    // 编码“.”和“%”，避免 Bukkit 把键当成嵌套路径；加载时还原。
                    qualityMap.put(encodeQualityKey(entry.getKey()), entry.getValue());
                }
            }
            configuration.set("quality-speeds", qualityMap);
        }

        List<Map<String, Object>> entryList = new ArrayList<Map<String, Object>>();
        for (LootEntry entry : entries) {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            map.put("id", entry.getId());
            map.put("weight", entry.getWeight());
            map.put("chance", entry.getChance());
            map.put("min-amount", entry.getMinAmount());
            map.put("max-amount", entry.getMaxAmount());
            if (entry.getCommand() != null && !entry.getCommand().isEmpty()) {
                map.put("command", entry.getCommand());
            }
            if (entry.getMoney() > 0) {
                map.put("money", entry.getMoney());
            }
            if (entry.getExp() > 0) {
                map.put("exp", entry.getExp());
            }
            if (entry.getPermission() != null && !entry.getPermission().isEmpty()) {
                map.put("permission", entry.getPermission());
            }
            if (entry.isAutoTier()) {
                map.put("tier", "auto");
            } else {
                map.put("rarity", entry.getRarity());
            }
            map.put("auto-enchant", entry.isAutoEnchant());
            if (entry.getDisplayName() != null && !entry.getDisplayName().isEmpty()) {
                map.put("display-name", entry.getDisplayName());
            }
            if (entry.getLore() != null && !entry.getLore().isEmpty()) {
                map.put("lore", new ArrayList<String>(entry.getLore()));
            }
            if (entry.getCraftEngineItem() != null && !entry.getCraftEngineItem().isEmpty()) {
                map.put("ce-item", entry.getCraftEngineItem());
            }
            // CE 条目也保存普通物品，作为 CE 未安装/构建失败时的外观回退。
            if (entry.getItem() != null) {
                Map<String, Object> itemMap = new LinkedHashMap<String, Object>();
                for (Map.Entry<String, Object> itemEntry : ItemUtil.serialize(entry.getItem()).entrySet()) {
                    itemMap.put(itemEntry.getKey(), itemEntry.getValue());
                }
                map.put("item", itemMap);
            }
            entryList.add(map);
        }
        configuration.set("entries", entryList);
        return configuration;
    }

    // ============================================================
    //  工具
    // ============================================================

    private static double clamp(double value, double min, double max) {
        // YAML 允许 .nan/.inf；直接 Math.max/min 会把 NaN 传进概率、金额和倍率，
        // 统一按最低值处理，保证配置写错时行为可预测。
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    /**
     * 清洗表级列表：去除首尾空白、空项、自引用与重复项，并限制数量。
     * 命令列表保留重复项（有些服务器确实会连续执行两次同样命令），只做裁剪与去空。
     */
    private static List<String> cleanStrings(List<String> source, String selfName,
                                              boolean skipSelf, boolean dedupe, int max, int maxLength) {
        List<String> result = new ArrayList<String>();
        if (source == null || max <= 0) {
            return result;
        }
        Set<String> seen = dedupe ? new HashSet<String>() : null;
        for (String raw : source) {
            if (raw == null) {
                continue;
            }
            String value = raw.trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > maxLength) {
                value = value.substring(0, maxLength);
            }
            if (skipSelf && selfName != null && value.equalsIgnoreCase(selfName)) {
                continue;
            }
            if (seen != null && !seen.add(value.toLowerCase(Locale.ROOT))) {
                continue;
            }
            result.add(value);
            if (result.size() >= max) {
                break;
            }
        }
        return result;
    }

    /** 本表是否写了品质速度覆盖；即使全局品质表为空，也要按品质节奏运行 */
    public boolean hasQualitySpeeds() {
        return !qualitySpeeds.isEmpty();
    }

    /** 品质速度：本表逐品质优先，未写的品质继续使用全局 */
    public double qualityMultiplier(String quality, SettingsSnapshot settings) {
        if (quality == null) {
            return 1.0D;
        }
        if (!qualitySpeeds.isEmpty()) {
            Double value = qualitySpeeds.get(quality.toUpperCase(Locale.ROOT));
            if (value != null && !value.isNaN() && !value.isInfinite()) {
                return Math.max(0.1D, value);
            }
        }
        return settings.qualityMultiplier(quality);
    }

    public long effectiveSearchMillis(SettingsSnapshot settings) {
        if (searchMillis >= 0) {
            return searchMillis;
        }
        return settings.defaultSearchMillis;
    }

    /**
     * 玩家是否满足这张表的访问权限与条件。
     * <p>
     * 搜刮界面、spill 与命令发奖都统一走这里，
     * 避免某条自动发放路径只检查物品权限而漏掉表级权限/条件。
     * 玩家为 null（例如环境击杀）时只允许“没有配置任何条件”的表，条件无法判断时必须失败关闭。
     */
    public boolean isAvailableTo(Player player) {
        String required = permission;
        if (required != null && !required.trim().isEmpty()) {
            if (player == null || !player.hasPermission(required)) {
                return false;
            }
        }
        if (player == null) {
            // 条件需要玩家世界/权限/余额等上下文；没有玩家时只有“无条件表”可用。
            return conditions == null || conditions.isEmpty();
        }
        return ConditionChecker.firstFailure(conditions, player) == null;
    }

    /** 显示名（已上色） */
    public String coloredName() {
        String source = displayName;
        NameCache cached = coloredNameCache;
        if (cached != null && source.equals(cached.source)) {
            return cached.value;
        }
        String value = Text.color(source);
        // 一次 volatile 写入发布“源值 + 结果”，并发时最多重复计算一次，不会错配。
        coloredNameCache = new NameCache(source, value);
        return value;
    }

    /** 纯文本显示名 */
    public String plainName() {
        String source = displayName;
        NameCache cached = plainNameCache;
        if (cached != null && source.equals(cached.source)) {
            return cached.value;
        }
        String value = Text.strip(source);
        plainNameCache = new NameCache(source, value);
        return value;
    }

    public LootEntry getEntry(int index) {
        if (index < 0 || index >= entries.size()) {
            return null;
        }
        return entries.get(index);
    }

    public synchronized void addEntry(LootEntry entry) {
        if (entry == null || entries.size() >= MAX_ENTRIES) {
            return;
        }
        entries.add(entry);
    }

    /**
     * 在指定位置插入条目。
     * 复制、导入等需要保持顺序的入口统一走这里，避免绕过 512 条硬上限。
     *
     * @return 插入成功返回 true；条目为空或已满返回 false
     */
    public synchronized boolean addEntryAt(int index, LootEntry entry) {
        if (entry == null || entries.size() >= MAX_ENTRIES) {
            return false;
        }
        int position = Math.max(0, Math.min(entries.size(), index));
        entries.add(position, entry);
        return true;
    }

    /** 条目数是否已达硬上限 */
    public boolean isFull() {
        return entries.size() >= MAX_ENTRIES;
    }

    public synchronized LootEntry removeEntry(int index) {
        if (index < 0 || index >= entries.size()) {
            return null;
        }
        return entries.remove(index);
    }

    // ============================================================
    //  Getter / Setter
    // ============================================================

    public String getName() {
        return name;
    }

    /** 仅由 LootManager 在重命名时调用，保证表名与文件名同步 */
    void setName(String name) {
        String clean = name == null ? "" : name.trim();
        if (clean.length() > 64) {
            clean = clean.substring(0, 64);
        }
        this.name = clean;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        String clean = displayName == null ? "" : displayName;
        if (clean.length() > 256) {
            clean = clean.substring(0, 256);
        }
        this.displayName = clean;
        this.coloredNameCache = null;
        this.plainNameCache = null;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getResetMillis() {
        return resetMillis;
    }

    public void setResetMillis(long resetMillis) {
        // -1 是一次性/永久，0 是不冷却；其余值限制在 10 年以内，避免 now + reset 溢出。
        this.resetMillis = Math.max(-1L, Math.min(315360000000L, resetMillis));
    }

    public boolean isGlobal() {
        return global;
    }

    public void setGlobal(boolean global) {
        this.global = global;
    }

    public boolean isAutoName() {
        return autoName;
    }

    public boolean isAutoLoot() {
        return autoLoot;
    }

    public void setAutoLoot(boolean autoLoot) {
        this.autoLoot = autoLoot;
    }

    public boolean isBreakBlock() {
        return breakBlock;
    }

    public void setBreakBlock(boolean breakBlock) {
        this.breakBlock = breakBlock;
    }

    public boolean isRoundDown() {
        return roundDown;
    }

    public void setRoundDown(boolean roundDown) {
        this.roundDown = roundDown;
    }

    public double getCost() {
        return cost;
    }

    public void setCost(double cost) {
        this.cost = clamp(cost, 0.0D, RollResult.MAX_MONEY);
    }

    public int getMinRolls() {
        return minRolls;
    }

    public void setMinRolls(int minRolls) {
        this.minRolls = Math.min(45, Math.max(1, minRolls));
        if (this.maxRolls < this.minRolls) {
            this.maxRolls = this.minRolls;
        }
    }

    public int getMaxRolls() {
        return maxRolls;
    }

    public void setMaxRolls(int maxRolls) {
        this.maxRolls = Math.min(45, Math.max(this.minRolls, maxRolls));
    }

    public long getSearchMillis() {
        return searchMillis;
    }

    public void setSearchMillis(long searchMillis) {
        // 与全局默认一样最多 24 小时，避免异常配置把 45 个格子的总时长算溢出。
        this.searchMillis = Math.max(-1L, Math.min(86400000L, searchMillis));
    }

    public double getCollectionChance() {
        return collectionChance;
    }

    public String getPermission() {
        return permission;
    }

    public void setPermission(String permission) {
        String clean = permission == null ? "" : permission.trim();
        if (clean.length() > 128) {
            clean = clean.substring(0, 128);
        }
        this.permission = clean;
    }

    public String getSound() {
        return sound;
    }

    public double getMoney() {
        return money;
    }

    public void setMoney(double money) {
        this.money = clamp(money, 0.0D, RollResult.MAX_MONEY);
    }

    public int getExp() {
        return exp;
    }

    public void setExp(int exp) {
        this.exp = Math.max(0, Math.min(1000000, exp));
    }

    public List<LootEntry> getEntries() {
        return entries;
    }

    public List<String> getCollections() {
        return collections;
    }

    /** 添加子奖池；空串、自引用和重复项会被拒绝 */
    public synchronized boolean addCollection(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.length() > 64 || clean.equalsIgnoreCase(name)
                || collections.size() >= 64) {
            return false;
        }
        for (String existing : collections) {
            if (existing.equalsIgnoreCase(clean)) {
                return false;
            }
        }
        collections.add(clean);
        return true;
    }

    public List<String> getCommands() {
        return commands;
    }

    /** 添加开箱命令；保留空格外的内容，只去掉首尾空白 */
    public synchronized boolean addCommandValue(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.length() > 8192 || commands.size() >= RollResult.MAX_COMMANDS) {
            return false;
        }
        commands.add(clean);
        return true;
    }

    /** 发奖时展示给玩家的消息列表 */
    public List<String> getMessages() {
        return messages;
    }

    /** 添加一条发奖消息；同一张表内允许重复，但限制总量防止刷屏 */
    public synchronized boolean addMessage(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.length() > 4096 || messages.size() >= RollResult.MAX_MESSAGES) {
            return false;
        }
        messages.add(clean);
        return true;
    }

    /** 删除指向某张表的子奖池引用，返回是否发生变化 */
    public synchronized boolean removeCollection(String name) {
        if (name == null) {
            return false;
        }
        boolean changed = false;
        for (int i = collections.size() - 1; i >= 0; i--) {
            if (collections.get(i).equalsIgnoreCase(name)) {
                collections.remove(i);
                changed = true;
            }
        }
        return changed;
    }

    /** 把某个子奖池引用改成新表名，返回是否发生变化 */
    public synchronized boolean replaceCollection(String oldName, String newName) {
        if (oldName == null || newName == null || oldName.equalsIgnoreCase(newName)) {
            return false;
        }
        boolean changed = false;
        for (int i = 0; i < collections.size(); i++) {
            if (collections.get(i).equalsIgnoreCase(oldName)) {
                collections.set(i, newName);
                changed = true;
            }
        }
        return changed;
    }

    public List<String> getConditions() {
        return conditions;
    }

    /** 添加条件；重复条件没有意义，直接拒绝 */
    public synchronized boolean addCondition(String value) {
        String clean = value == null ? "" : value.trim();
        if (clean.isEmpty() || clean.length() > 512 || conditions.size() >= 128) {
            return false;
        }
        for (String existing : conditions) {
            if (existing.equalsIgnoreCase(clean)) {
                return false;
            }
        }
        conditions.add(clean);
        return true;
    }

    /** 表名的安全形式（小写、只保留字母数字下划线） */
    public static String safeName(String input) {
        if (input == null) {
            return "loot";
        }
        String lower = input.toLowerCase(Locale.ROOT).replace(' ', '_');
        StringBuilder builder = new StringBuilder(64);
        for (char c : lower.toCharArray()) {
            if (builder.length() >= 64) {
                break;
            }
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                builder.append(c);
            }
        }
        return builder.length() == 0 ? "loot" : builder.toString();
    }
}
