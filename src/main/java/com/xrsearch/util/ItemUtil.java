package com.xrsearch.util;

import com.xrsearch.compat.Compat;
import org.bukkit.Color;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.SkullMeta;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 物品工具类。
 * <p>
 * 负责把 ItemStack 转成可读的 YAML 结构再转回来。
 * 之所以自己写序列化而不直接用 Bukkit 的 serialize()，
 * 是因为后者会把附魔对象整个写进去，跨版本（1.8 <-> 1.13+）读取时会因为附魔改名而失败。
 */
public final class ItemUtil {

    private static final int MAX_LORE_LINES = 32;
    private static final int MAX_TEXT_LENGTH = 512;
    private static final int MAX_ENCHANTS = 64;

    private ItemUtil() {
    }

    /** 限制外部物品数据长度，避免网页/配置文件写入超大字符串拖垮主线程。 */
    private static String limit(String value, int max) {
        if (value == null) {
            return "";
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    /**
     * 把 ItemStack 写成 Map，可直接交给 YamlConfiguration 保存。
     */
    public static Map<String, Object> serialize(ItemStack item) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        if (item == null) {
            map.put("material", "STONE");
            map.put("amount", 1);
            return map;
        }
        map.put("material", item.getType().name());
        map.put("amount", item.getAmount());
        try {
            map.put("data", item.getDurability());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:55", t);
            map.put("data", 0);
        }

        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (meta.hasDisplayName()) {
                map.put("name", limit(meta.getDisplayName(), MAX_TEXT_LENGTH));
            }
            if (meta.hasLore()) {
                List<String> lore = new ArrayList<String>();
                for (String line : meta.getLore()) {
                    if (lore.size() >= MAX_LORE_LINES) {
                        break;
                    }
                    lore.add(limit(line, MAX_TEXT_LENGTH));
                }
                map.put("lore", lore);
            }
            if (!meta.getEnchants().isEmpty()) {
                Map<String, Object> enchants = new LinkedHashMap<String, Object>();
                for (Map.Entry<Enchantment, Integer> entry : meta.getEnchants().entrySet()) {
                    if (enchants.size() >= MAX_ENCHANTS) {
                        break;
                    }
                    enchants.put(entry.getKey().getName(), entry.getValue());
                }
                map.put("enchants", enchants);
            }
            if (Compat.isUnbreakable(meta)) {
                map.put("unbreakable", true);
            }
            int modelData = Compat.getCustomModelData(meta);
            if (modelData > 0) {
                map.put("custom-model-data", modelData);
            }
            if (meta instanceof SkullMeta) {
                String owner = null;
                try {
                    owner = ((SkullMeta) meta).getOwner();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:95", t);
                    // 1.13+ 可能返回 null
                }
                if (owner != null && !owner.isEmpty()) {
                    map.put("skull-owner", limit(owner, 128));
                }
            }
            if (meta instanceof LeatherArmorMeta) {
                Color color = ((LeatherArmorMeta) meta).getColor();
                if (color != null) {
                    map.put("color", String.format("%06X", color.asRGB()));
                }
            }
        }
        return map;
    }

    /**
     * 从 Map 还原 ItemStack。
     */
    @SuppressWarnings("unchecked")
    public static ItemStack deserialize(Map<?, ?> map) {
        if (map == null) {
            return null;
        }
        String materialName = limit(String.valueOf(map.get("material")), 64);
        short data = 0;
        Object dataObject = map.get("data");
        if (dataObject != null) {
            data = (short) Text.parseInt(String.valueOf(dataObject), 0);
        }
        // 1.13+ 的颜色/变种已经编码在材质名里，不能再把旧数据值写到新物品上，
        // 否则 RED_WOOL 会被当成“耐久 14”的现代物品，染料等物品也可能被误标记。
        // 只有 1.12 及以下才需要从旧名称/数据值推断。
        if (data == 0 && !Compat.isAtLeast(13)) {
            data = MaterialCompat.dataOf(materialName);
        }

        // 先尝试把旧式“名称 + 数据值”一起解析：1.13+ 的 WOOL + data:14 必须映射成 RED_WOOL，
        // 不能只按 WOOL 查到空气或白色羊毛。现代材质名本身已包含颜色，所以只在没有冒号时追加。
        Material material = null;
        if (data > 0 && materialName.indexOf(':') < 0) {
            material = MaterialCompat.match(materialName + ":" + data);
        }
        if (material == null) {
            material = MaterialCompat.match(materialName);
        }
        if (material == null) {
            // 坏材质不能被静默替换成石头，否则一个写错的条目会凭空发放石头。
            // 返回 null，让 LootEntry 按“无物品条目”处理。
            return null;
        }
        int amount = 1;
        Object amountObject = map.get("amount");
        if (amountObject != null) {
            amount = Text.parseInt(String.valueOf(amountObject), 1);
        }
        // 按材质自身的堆叠上限钳制，避免网页/手写配置生成 64 把剑这类超堆叠物品。
        int stackLimit = 64;
        try {
            stackLimit = Math.max(1, Math.min(64, material.getMaxStackSize()));
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:156", t);
            stackLimit = 64;
        }
        amount = Math.max(1, Math.min(stackLimit, amount));

        ItemStack item;
        try {
            if (Compat.isAtLeast(13)) {
                item = new ItemStack(material, amount);
                // 1.13+ 的数据值只在“可损耗材质”上代表耐久伤害；羊毛/染料等颜色已编码进材质名，
                // 因此 RED_WOOL + data:14 绝不能写进耐久，否则会得到一件损坏的红色羊毛。
                if (data > 0 && material.getMaxDurability() > 0) {
                    try {
                        item.setDurability(data);
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:170", t);
                        // 忽略
                    }
                }
            } else {
                item = new ItemStack(material, amount, data);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:177", t);
            item = new ItemStack(material, amount);
        }

        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return item;
        }
        Object nameObject = map.get("name");
        if (nameObject != null) {
            meta.setDisplayName(Text.color(limit(String.valueOf(nameObject), MAX_TEXT_LENGTH)));
        }
        Object loreObject = map.get("lore");
        if (loreObject instanceof List) {
            List<String> lore = new ArrayList<String>();
            for (Object line : (List<Object>) loreObject) {
                if (lore.size() >= MAX_LORE_LINES) {
                    break;
                }
                lore.add(Text.color(limit(String.valueOf(line), MAX_TEXT_LENGTH)));
            }
            meta.setLore(lore);
        }
        Object enchantObject = map.get("enchants");
        if (enchantObject instanceof Map) {
            int enchantCount = 0;
            for (Map.Entry<Object, Object> entry : ((Map<Object, Object>) enchantObject).entrySet()) {
                if (enchantCount++ >= MAX_ENCHANTS) {
                    break;
                }
                try {
                    Enchantment enchantment = Compat.getEnchantment(limit(String.valueOf(entry.getKey()), 64));
                    if (enchantment != null) {
                        int level = Math.max(1, Math.min(255,
                                Text.parseInt(String.valueOf(entry.getValue()), 1)));
                        meta.addEnchant(enchantment, level, true);
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:214", t);
                    // 单个非法附魔不能让整张战利品表加载失败。
                }
            }
        }
        if (Boolean.parseBoolean(String.valueOf(map.get("unbreakable")))) {
            Compat.setUnbreakable(meta, true);
        }
        Object modelObject = map.get("custom-model-data");
        if (modelObject != null) {
            Compat.setCustomModelData(meta, Text.parseInt(String.valueOf(modelObject), 0));
        }
        if (meta instanceof SkullMeta) {
            Object owner = map.get("skull-owner");
            if (owner != null) {
                Compat.setSkullOwner((SkullMeta) meta, limit(String.valueOf(owner), 128));
            }
        }
        if (meta instanceof LeatherArmorMeta) {
            Object colorObject = map.get("color");
            if (colorObject != null) {
                try {
                    ((LeatherArmorMeta) meta).setColor(Color.fromRGB(Integer.parseInt(String.valueOf(colorObject), 16)));
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:237", t);
                    // 忽略
                }
            }
        }
        item.setItemMeta(meta);
        return item;
    }

    /** 深拷贝一件物品（数量、附魔、Lore 全部复制） */
    public static ItemStack copy(ItemStack item) {
        if (item == null) {
            return null;
        }
        try {
            return item.clone();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:253", t);
            try {
                return new ItemStack(item.getType(), item.getAmount());
            } catch (Throwable tAgain) {
                // 第三方物品的 type/amount 可能已损坏；返回 null 由调用方决定跳过或兜底，
                // 不能在这里抛异常把整次搜刮/发奖流程打断。
                return null;
            }
        }
    }

    /** 判断物品是否为空 */
    public static boolean isAir(ItemStack item) {
        return Compat.isEmpty(item);
    }

    /** 取物品显示名（优先自定义名称，其次本地化材质名） */
    public static String displayName(ItemStack item) {
        if (item == null) {
            return "空";
        }
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasDisplayName()) {
            return meta.getDisplayName();
        }
        return Text.materialName(item.getType().name());
    }

    /** 取带数量的显示名，例如 "钻石 x3" */
    public static String displayNameWithAmount(ItemStack item) {
        if (item == null) {
            return "空";
        }
        String name = displayName(item);
        if (item.getAmount() > 1) {
            return name + " x" + item.getAmount();
        }
        return name;
    }

    /** 快速构造一个 GUI 图标。 */
    public static ItemStack guiItem(Material material, String name, List<String> lore) {
        ItemStack item = new ItemStack(material, 1);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            if (name != null) {
                meta.setDisplayName(Text.color(limit(name, MAX_TEXT_LENGTH)));
            }
            if (lore != null && !lore.isEmpty()) {
                List<String> cleaned = new ArrayList<String>();
                for (String line : lore) {
                    if (cleaned.size() >= MAX_LORE_LINES) {
                        break;
                    }
                    cleaned.add(Text.color(limit(line, MAX_TEXT_LENGTH)));
                }
                meta.setLore(cleaned);
            }
            item.setItemMeta(meta);
        }
        return item;
    }

    /** 快速构造 GUI 图标（可变参数 Lore） */
    public static ItemStack guiItem(Material material, String name, String... lore) {
        List<String> lines = new ArrayList<String>();
        for (String line : lore) {
            lines.add(line);
        }
        return guiItem(material, name, lines);
    }

    /** 生成占位玻璃板 */
    public static ItemStack glassPane(String colorName, String name) {
        Material material = MaterialCompat.firstOf(
                colorName + "_STAINED_GLASS_PANE",
                "STAINED_GLASS_PANE",
                "GLASS_PANE",
                "THIN_GLASS");
        ItemStack item = guiItem(material, name, new ArrayList<String>());
        // 1.8-1.12 的颜色在 data 值里，现代服务端已经编码进材质名。
        applyLegacyData(item, colorName + "_STAINED_GLASS_PANE");
        return item;
    }

    /** 给 1.12 及以下的颜色材质补上数据值；现代版本不做任何事。 */
    public static void applyLegacyData(ItemStack item, String materialName) {
        if (item == null || materialName == null || Compat.isAtLeast(13)) {
            return;
        }
        short data = MaterialCompat.dataOf(materialName);
        if (data > 0) {
            try {
                item.setDurability(data);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:347", t);
                // 忽略
            }
        }
    }

    /** 解析 "1-3" 这种数量范围 */
    public static int[] parseRange(String input, int defaultMin, int defaultMax) {
        if (input == null || input.trim().isEmpty()) {
            return new int[]{defaultMin, defaultMax};
        }
        try {
            String text = input.trim();
            if (text.contains("-")) {
                String[] parts = text.split("-", 2);
                int min = Integer.parseInt(parts[0].trim());
                int max = Integer.parseInt(parts[1].trim());
                if (min > max) {
                    int temp = min;
                    min = max;
                    max = temp;
                }
                return new int[]{Math.max(1, min), Math.max(1, max)};
            }
            int value = Integer.parseInt(text);
            return new int[]{Math.max(1, value), Math.max(1, value)};
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/ItemUtil.java:373", t);
            return new int[]{defaultMin, defaultMax};
        }
    }

}
