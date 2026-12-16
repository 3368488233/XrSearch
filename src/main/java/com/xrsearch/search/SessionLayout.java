package com.xrsearch.search;

import java.util.Arrays;
import java.util.Random;

/**
 * 搜刮界面的格位摆放与揭示顺序（纯 Java，不依赖 Bukkit）。
 * <p>
 * 抽出来单独放一个类，是为了让“物品摆在哪些格子、按什么顺序亮起”可以脱离
 * 服务端在单元测试里用固定种子验证；SearchSession 只负责把它算好的结果写进物品栏。
 */
final class SessionLayout {

    private SessionLayout() {
    }

    /**
     * 计算本会话的战利品格位。
     *
     * @param lootSlotCount 容器总格数（27 或 45）
     * @param count         实际物品数（不超过 lootSlotCount）
     * @param slotRows      行数（3 或 5）
     * @param slotPlacement 摆放模式：SEQUENTIAL 顺排，其余按 RANDOM 处理
     * @param revealOrder   揭示顺序：RANDOM / TOP_TO_BOTTOM / 其余按行优先
     * @param lootSlots     输出数组，前 count 个元素写入结果
     * @param random        随机源；生产传 ThreadLocalRandom，测试可传固定种子 Random
     */
    static void arrange(int lootSlotCount, int count, int slotRows,
                        String slotPlacement, String revealOrder,
                        int[] lootSlots, Random random) {
        if (count <= 0 || lootSlots == null || lootSlotCount <= 0) {
            return;
        }
        if ("SEQUENTIAL".equalsIgnoreCase(slotPlacement)) {
            for (int i = 0; i < count; i++) {
                lootSlots[i] = slotForIndex(i, slotRows, revealOrder);
            }
        } else {
            int limit = Math.min(lootSlotCount, lootSlots.length);
            for (int i = 0; i < limit; i++) {
                lootSlots[i] = i;
            }
            for (int i = 0; i < count; i++) {
                int swap = i + random.nextInt(lootSlotCount - i);
                int value = lootSlots[i];
                lootSlots[i] = lootSlots[swap];
                lootSlots[swap] = value;
            }
        }
        if ("RANDOM".equalsIgnoreCase(revealOrder)) {
            // 只打乱前 count 个已抽中的格位，Fisher-Yates 不需要额外集合。
            for (int i = count - 1; i > 0; i--) {
                int swap = random.nextInt(i + 1);
                int value = lootSlots[i];
                lootSlots[i] = lootSlots[swap];
                lootSlots[swap] = value;
            }
        } else if ("TOP_TO_BOTTOM".equalsIgnoreCase(revealOrder)) {
            // 最多 45 个，插入排序的常数和缓存局部性都优于装箱排序。
            for (int i = 1; i < count; i++) {
                int value = lootSlots[i];
                int rank = revealRank(value, slotRows);
                int j = i - 1;
                while (j >= 0 && revealRank(lootSlots[j], slotRows) > rank) {
                    lootSlots[j + 1] = lootSlots[j];
                    j--;
                }
                lootSlots[j + 1] = value;
            }
        } else {
            Arrays.sort(lootSlots, 0, count);
        }
    }

    /** 逐列揭示时的格位序号：0,9,18,...,1,10,19,... */
    static int revealRank(int slot, int slotRows) {
        return (slot % 9) * slotRows + (slot / 9);
    }

    /**
     * 顺序摆放时的第 index 个战利品格位。
     * TOP_TO_BOTTOM 是“逐列”：0,9,18,27,36,1,10...；其它值按行优先。
     */
    static int slotForIndex(int index, int slotRows, String revealOrder) {
        if ("TOP_TO_BOTTOM".equalsIgnoreCase(revealOrder)) {
            // 逐列：0,9,18,1,10,19...；先算余数再乘列宽，括号写清楚避免读错优先级。
            return ((index % slotRows) * 9) + (index / slotRows);
        }
        return index;
    }
}
