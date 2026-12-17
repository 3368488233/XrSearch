package com.xrsearch.loot;

import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.Text;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import com.xrsearch.hook.CraftEngineHook;

/**
 * 单条战利品。
 * <p>
 * 一条战利品可以是：
 * <ul>
 *   <li>物品（item 不为空）</li>
 *   <li>命令奖励（command 不为空）</li>
 *   <li>纯金钱 / 纯经验</li>
 * </ul>
 * 权重（weight）决定被抽中的相对概率，概率（chance）决定是否参与本次抽取。
 */
public class LootEntry {

    /** 单个条目权重上限：防止 .inf 或恶意超大权重让总权重溢出为 Infinity/NaN */
    private static final double MAX_WEIGHT = 1000000.0D;
    /** 单条 Lore 最大行数与单行最大长度，避免坏配置把 GUI 坐标计算/内存拖垮 */
    private static final int MAX_LORE_LINES = 32;
    private static final int MAX_TEXT_LENGTH = 512;
    /** 命令可能包含 tellraw 的 JSON，单独放宽；仍限制长度防止网页/配置写入超大命令。 */
    private static final int MAX_COMMAND_LENGTH = 8192;

    /** 条目唯一编号，用于编辑与删除 */
    private volatile String id = "";
    /** 物品，可能为 null（纯命令/金钱条目，或 CraftEngine 自定义物品只存 ID） */
    private volatile ItemStack item;
    /** CraftEngine 自定义物品 ID；非空时在抽取时通过 CE API 构建真实物品 */
    private volatile String craftEngineItem = "";
    /** 权重，越大越容易被抽中 */
    private volatile double weight = 1.0D;
    /** 概率，0-100，先按此概率判定是否参与抽取 */
    private volatile double chance = 100.0D;
    /** 最小数量 */
    private volatile int minAmount = 1;
    /** 最大数量 */
    private volatile int maxAmount = 1;
    /** 控制台命令，%player% 会被替换 */
    private volatile String command = "";
    /** 金钱奖励 */
    private volatile double money = 0.0D;
    /** 经验奖励 */
    private volatile int exp = 0;
    /** 需要该权限才会被抽中，空串表示不限制 */
    private volatile String permission = "";
    /** 稀有度 */
    private volatile String rarity = "COMMON";
    /** 是否按材质与附魔自动计算品质（PhatLoots tiers） */
    private volatile boolean autoTier = false;
    /** 是否自动附魔 */
    private volatile boolean autoEnchant = false;
    /** 自定义名称 */
    private volatile String displayName = "";
    /** 自定义描述；复制写列表，编辑器与搜索线程不会互相抛 ConcurrentModificationException */
    private volatile List<String> lore =
            new CopyOnWriteArrayList<String>();

    public LootEntry() {
    }

    public LootEntry(ItemStack item) {
        this.item = safeCopy(item);
        this.id = java.util.UUID.randomUUID().toString().substring(0, 8);
    }

    /** 统一入口：空气视为无效条目，其余物品复制，避免编辑器缓存与抽取线程互相改数量/NBT。 */
    private static ItemStack safeCopy(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) {
            return null;
        }
        return ItemUtil.copy(item);
    }

    // ============================================================
    //  读取
    // ============================================================

    @SuppressWarnings("unchecked")
    public static LootEntry deserialize(Map<?, ?> map) {
        if (map == null) {
            return null;
        }
        LootEntry entry = new LootEntry();
        entry.id = limit(string(map.get("id"), java.util.UUID.randomUUID().toString().substring(0, 8)), 64);
        entry.weight = clamp(number(map.get("weight"), 1.0D), 0.0D, MAX_WEIGHT);
        entry.chance = clamp(number(map.get("chance"), 100.0D), 0.0D, 100.0D);
        entry.minAmount = (int) clamp(number(map.get("min-amount"), 1), 1, 64);
        entry.maxAmount = (int) clamp(number(map.get("max-amount"), entry.minAmount),
                entry.minAmount, 64);
        entry.command = limit(string(map.get("command"), "").trim(), MAX_COMMAND_LENGTH);
        entry.money = clamp(number(map.get("money"), 0.0D), 0.0D, RollResult.MAX_MONEY);
        entry.exp = (int) Math.max(0L, Math.min((long) RollResult.MAX_EXP, (long) number(map.get("exp"), 0)));
        entry.craftEngineItem = limit(string(map.get("ce-item"),
                string(map.get("craftengine-item"), "")).trim(), 128);
        entry.permission = limit(string(map.get("permission"), "").trim(), 128);
        entry.rarity = limit(string(map.get("rarity"), "COMMON"), 32).toUpperCase(Locale.ROOT);
        Object tierObject = map.get("tier");
        if (tierObject != null) {
            String tier = limit(String.valueOf(tierObject).trim(), 32);
            if ("auto".equalsIgnoreCase(tier) || "true".equalsIgnoreCase(tier)) {
                entry.autoTier = true;
            } else if (!tier.isEmpty() && !"false".equalsIgnoreCase(tier)) {
                entry.rarity = limit(tier, 32).toUpperCase(Locale.ROOT);
            }
        }
        entry.autoEnchant = bool(map.get("auto-enchant"), false);
        entry.displayName = limit(string(map.get("display-name"), ""), 128);
        entry.lore = new CopyOnWriteArrayList<String>();
        Object loreObject = map.get("lore");
        if (loreObject instanceof List) {
            for (Object line : (List<Object>) loreObject) {
                if (entry.lore.size() >= MAX_LORE_LINES) {
                    break;
                }
                String text = limit(String.valueOf(line), MAX_TEXT_LENGTH);
                if (!text.trim().isEmpty()) {
                    entry.lore.add(text);
                }
            }
        }
        Object itemObject = map.get("item");
        if (itemObject instanceof Map) {
            Map<String, Object> itemMap = new LinkedHashMap<String, Object>();
            for (Map.Entry<?, ?> itemEntry : ((Map<?, ?>) itemObject).entrySet()) {
                itemMap.put(String.valueOf(itemEntry.getKey()), itemEntry.getValue());
            }
            entry.item = safeCopy(ItemUtil.deserialize(itemMap));
        }
        // CE 正常时优先用 CE ID 重建完整 NBT；CE 暂时缺失时保留普通 item 作为回退，
        // 不能让整条战利品静默消失。
        return entry;
    }

    /** 从 Map 读取文本值 */
    private static String string(Object value, String defaultValue) {
        return value == null ? defaultValue : String.valueOf(value);
    }

    /** 从 Map 读取数字 */
    private static double number(Object value, double defaultValue) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value == null) {
            return defaultValue;
        }
        try {
            return Double.parseDouble(String.valueOf(value));
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootEntry.java:162", t);
            return defaultValue;
        }
    }

    /** 限制外部配置字符串长度，避免单条 Lore/命令把界面或日志撑爆。 */
    private static String limit(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static double clamp(double value, double min, double max) {
        // YAML 允许 .nan/.inf；直接 Math.max/min 会把 NaN 传进概率、金额和倍率，
        // 统一按最低值处理，保证配置写错时行为可预测。
        if (Double.isNaN(value)) {
            return min;
        }
        return Math.max(min, Math.min(max, value));
    }

    /** 从 Map 读取布尔值 */
    private static boolean bool(Object value, boolean defaultValue) {
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value == null) {
            return defaultValue;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    // ============================================================
    //  工具
    // ============================================================

    /** 是否为空条目（没有任何奖励） */
    public boolean isEmpty() {
        return item == null && (craftEngineItem == null || craftEngineItem.isEmpty())
                && (command == null || command.isEmpty()) && money <= 0 && exp <= 0;
    }

    /** 展示用名称 */
    public String describe() {
        if (craftEngineItem != null && !craftEngineItem.isEmpty()) {
            return "CE物品: " + craftEngineItem;
        }
        if (item != null) {
            return ItemUtil.displayNameWithAmount(item);
        }
        if (command != null && !command.isEmpty()) {
            return "命令: " + command;
        }
        if (money > 0) {
            return "金钱 x" + money;
        }
        if (exp > 0) {
            return "经验 x" + exp;
        }
        return "空条目";
    }

    /** 深拷贝，用于复制条目 */
    public LootEntry copy() {
        LootEntry copy = new LootEntry();
        copy.id = java.util.UUID.randomUUID().toString().substring(0, 8);
        copy.craftEngineItem = craftEngineItem;
        copy.item = ItemUtil.copy(item);
        copy.weight = weight;
        copy.chance = chance;
        copy.minAmount = minAmount;
        copy.maxAmount = maxAmount;
        copy.command = command;
        copy.money = money;
        copy.exp = exp;
        copy.permission = permission;
        copy.rarity = rarity;
        copy.autoTier = autoTier;
        copy.autoEnchant = autoEnchant;
        copy.displayName = displayName;
        copy.lore = new CopyOnWriteArrayList<String>(
                lore == null ? java.util.Collections.<String>emptyList() : lore);
        return copy;
    }

    // ============================================================
    //  Getter / Setter
    // ============================================================

    public String getId() {
        return id;
    }

    public ItemStack getItem() {
        return item;
    }

    public void setItem(ItemStack item) {
        this.item = safeCopy(item);
    }

    public String getCraftEngineItem() {
        return craftEngineItem;
    }

    public void setCraftEngineItem(String craftEngineItem) {
        this.craftEngineItem = craftEngineItem == null ? "" : limit(craftEngineItem.trim(), 128);
        // 保留普通 item 作为 CE 缺失/构建失败时的外观回退；正常发放仍优先使用 CE ID。
    }

    /** 用于编辑器显示：CE 条目在重载后没有缓存 ItemStack，按 ID 现场构建一个 */
    public ItemStack getDisplayItem() {
        if (craftEngineItem != null && !craftEngineItem.isEmpty()) {
            ItemStack built = CraftEngineHook.createItem(craftEngineItem, 1);
            if (built != null) {
                return built;
            }
        }
        return item;
    }

    public double getWeight() {
        return weight;
    }

    public void setWeight(double weight) {
        this.weight = clamp(weight, 0.0D, MAX_WEIGHT);
    }

    public double getChance() {
        return chance;
    }

    public void setChance(double chance) {
        this.chance = clamp(chance, 0.0D, 100.0D);
    }

    public int getMinAmount() {
        return minAmount;
    }

    public void setMinAmount(int minAmount) {
        this.minAmount = Math.max(1, Math.min(64, minAmount));
        if (this.maxAmount < this.minAmount) {
            this.maxAmount = this.minAmount;
        }
    }

    public int getMaxAmount() {
        return maxAmount;
    }

    public void setMaxAmount(int maxAmount) {
        this.maxAmount = Math.max(this.minAmount, Math.min(64, maxAmount));
    }

    public String getCommand() {
        return command;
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
        this.exp = Math.max(0, Math.min(RollResult.MAX_EXP, exp));
    }

    public String getPermission() {
        return permission;
    }

    public void setPermission(String permission) {
        this.permission = permission == null ? "" : limit(permission.trim(), 128);
    }

    public String getRarity() {
        return rarity;
    }

    public void setRarity(String rarity) {
        this.rarity = rarity == null ? "COMMON" : limit(rarity, 32).toUpperCase(Locale.ROOT);
    }

    public boolean isAutoTier() {
        return autoTier;
    }

    public void setAutoTier(boolean autoTier) {
        this.autoTier = autoTier;
    }

    /** 解析这条战利品最终使用的品质。 */
    public String resolveRarity(ItemStack item) {
        if (autoTier) {
            return TierCalculator.calculate(item);
        }
        return rarity == null ? "COMMON" : rarity.toUpperCase(Locale.ROOT);
    }

    public boolean isAutoEnchant() {
        return autoEnchant;
    }

    public void setAutoEnchant(boolean autoEnchant) {
        this.autoEnchant = autoEnchant;
    }

    public String getDisplayName() {
        return displayName;
    }

    public void setDisplayName(String displayName) {
        this.displayName = displayName == null ? "" : limit(displayName, 128);
    }

    public List<String> getLore() {
        return lore;
    }

    public void setLore(List<String> lore) {
        List<String> cleaned = new ArrayList<String>();
        if (lore != null) {
            for (String line : lore) {
                if (cleaned.size() >= MAX_LORE_LINES) {
                    break;
                }
                if (line != null && !line.trim().isEmpty()) {
                    cleaned.add(limit(line, MAX_TEXT_LENGTH));
                }
            }
        }
        this.lore = new CopyOnWriteArrayList<String>(cleaned);
    }

    /** 稀有度定义 */
    public static final class Rarity {

        private static final Map<String, String> COLORS = new LinkedHashMap<String, String>();
        private static final Map<String, String> NAMES = new LinkedHashMap<String, String>();

        static {
            COLORS.put("COMMON", "&f");
            COLORS.put("UNCOMMON", "&a");
            COLORS.put("RARE", "&9");
            COLORS.put("EPIC", "&5");
            COLORS.put("LEGENDARY", "&6");
            COLORS.put("MYTHIC", "&c");

            NAMES.put("COMMON", "普通");
            NAMES.put("UNCOMMON", "优秀");
            NAMES.put("RARE", "稀有");
            NAMES.put("EPIC", "史诗");
            NAMES.put("LEGENDARY", "传说");
            NAMES.put("MYTHIC", "神话");
        }

        private Rarity() {
        }

        public static String color(String rarity) {
            if (rarity == null) {
                return "&f";
            }
            String value = COLORS.get(rarity.toUpperCase(Locale.ROOT));
            return value == null ? "&f" : value;
        }

        public static String display(String rarity) {
            if (rarity == null) {
                return "普通";
            }
            String value = NAMES.get(rarity.toUpperCase(Locale.ROOT));
            return value == null ? "普通" : value;
        }

        public static List<String> all() {
            return new ArrayList<String>(COLORS.keySet());
        }

        public static String next(String current) {
            List<String> all = all();
            int index = all.indexOf(current == null ? "COMMON" : current.toUpperCase(Locale.ROOT));
            if (index < 0 || index + 1 >= all.size()) {
                return all.get(0);
            }
            return all.get(index + 1);
        }

        public static String colored(String rarity) {
            return Text.color(color(rarity) + display(rarity));
        }
    }
}
