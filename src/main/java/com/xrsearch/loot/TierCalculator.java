package com.xrsearch.loot;

import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 品质（Tier）计算器。
 * <p>
 * PhatLoots 的 tiers 会按材质与附魔给物品打分，再映射成品质。
 * 这里保留同样的核心规则，但不依赖任何外部配置：
 * <ul>
 *   <li>材质基础分：木/皮革/石 1，金/锁链/铁 2，弓/弩/三叉戟 3，钻石 4，下界合金 5</li>
 *   <li>附魔分：每级 1 分，最高按 5 级计入，避免单条超模附魔直接顶到传说</li>
 *   <li>总分 0-2 普通、3-5 优秀、6-9 稀有、10-14 史诗、15 以上传说</li>
 * </ul>
 * 该评分只影响名称、Lore 与揭晓速度，不影响掉落概率。
 */
public final class TierCalculator {

    /** 材质 -> 基础分；材质枚举有限，缓存后每件自动品质物品不再跑 name()/contains */
    private static final Map<Material, Integer> MATERIAL_SCORES =
            new ConcurrentHashMap<Material, Integer>();

    private TierCalculator() {
    }

    /** 计算物品品质，返回 COMMON/UNCOMMON/RARE/EPIC/LEGENDARY。 */
    public static String calculate(ItemStack item) {
        if (item == null || item.getType() == null) {
            return "COMMON";
        }
        int score;
        try {
            score = materialScore(item.getType());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/TierCalculator.java:41", t);
            return "COMMON";
        }
        try {
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                for (Map.Entry<Enchantment, Integer> entry : meta.getEnchants().entrySet()) {
                    int level = entry.getValue() == null ? 1 : entry.getValue();
                    score += Math.max(1, Math.min(5, level));
                }
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/TierCalculator.java:52", t);
            // 第三方自定义 NBT/附魔实现可能抛异常；品质只影响名称与揭晓速度，
            // 不能让一次读取失败中断整次搜刮。
        }
        if (score >= 15) {
            return "LEGENDARY";
        }
        if (score >= 10) {
            return "EPIC";
        }
        if (score >= 6) {
            return "RARE";
        }
        if (score >= 3) {
            return "UNCOMMON";
        }
        return "COMMON";
    }

    /** 材质基础分。 */
    public static int materialScore(Material material) {
        if (material == null) {
            return 0;
        }
        Integer cached = MATERIAL_SCORES.get(material);
        if (cached != null) {
            return cached;
        }
        int score = computeMaterialScore(material);
        MATERIAL_SCORES.put(material, score);
        return score;
    }

    private static int computeMaterialScore(Material material) {
        String name = material.name().toUpperCase(Locale.ROOT);
        if (name.contains("NETHERITE")) {
            return 5;
        }
        if (name.contains("DIAMOND")) {
            return 4;
        }
        if (name.equals("ELYTRA") || name.equals("TRIDENT") || name.equals("CROSSBOW")
                || name.equals("BOW") || name.equals("ENCHANTED_GOLDEN_APPLE")) {
            return 3;
        }
        if (name.contains("IRON") || name.contains("CHAINMAIL") || name.contains("GOLDEN")
                || name.contains("GOLD_") || name.equals("GOLDEN_APPLE")) {
            return 2;
        }
        if (name.contains("WOODEN") || name.contains("WOOD_") || name.contains("LEATHER")
                || name.contains("STONE")) {
            return 1;
        }
        return 0;
    }
}
