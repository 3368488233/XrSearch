package com.xrsearch.loot;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 材质评分边界；枚举来自 1.8.8 API，测试不需要启动服务端。 */
class TierCalculatorTest {

    @Test
    void materialScoresMatchDocumentedTiers() {
        assertEquals(4, TierCalculator.materialScore(Material.DIAMOND_SWORD));
        assertEquals(3, TierCalculator.materialScore(Material.BOW));
        assertEquals(2, TierCalculator.materialScore(Material.IRON_SWORD));
        assertEquals(2, TierCalculator.materialScore(Material.GOLDEN_APPLE));
        assertEquals(1, TierCalculator.materialScore(Material.WOOD_SWORD));
        assertEquals(1, TierCalculator.materialScore(Material.STONE));
        assertEquals(0, TierCalculator.materialScore(Material.DIRT));
        assertEquals(0, TierCalculator.materialScore(null));
    }
}