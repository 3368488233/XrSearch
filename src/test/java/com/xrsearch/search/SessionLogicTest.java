package com.xrsearch.search;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * SearchSession 抽出的纯 Java 判定层测试：不碰 Bukkit，固定随机种子即可穷举边界。
 */
class SessionLogicTest {

    @Test
    void sequentialPlacementFollowsRowOrColumnOrder() {
        int[] slots = new int[45];
        SessionLayout.arrange(27, 4, 3, "SEQUENTIAL", "LEFT_TO_RIGHT", slots, new Random(1));
        assertArrayEquals(new int[]{0, 1, 2, 3}, Arrays.copyOf(slots, 4));

        SessionLayout.arrange(45, 10, 5, "SEQUENTIAL", "TOP_TO_BOTTOM", slots, new Random(1));
        assertArrayEquals(new int[]{0, 9, 18, 27, 36, 1, 10, 19, 28, 37}, Arrays.copyOf(slots, 10));
    }

    @Test
    void randomPlacementIsDeterministicPermutationAndUnique() {
        int[] a = new int[45];
        int[] b = new int[45];
        SessionLayout.arrange(45, 12, 5, "RANDOM", "LEFT_TO_RIGHT", a, new Random(20261216L));
        SessionLayout.arrange(45, 12, 5, "RANDOM", "LEFT_TO_RIGHT", b, new Random(20261216L));
        int[] first = Arrays.copyOf(a, 12);
        assertArrayEquals(first, Arrays.copyOf(b, 12));
        boolean[] seen = new boolean[45];
        for (int v : first) {
            assertTrue(v >= 0 && v < 45);
            assertFalse(seen[v], "重复格位 " + v);
            seen[v] = true;
        }
        // 前 12 个元素应按行优先升序揭示
        int[] sorted = first.clone();
        Arrays.sort(sorted);
        assertArrayEquals(sorted, first);
    }

    @Test
    void topToBottomRevealSortsByColumnRank() {
        int[] slots = new int[45];
        SessionLayout.arrange(45, 10, 5, "RANDOM", "TOP_TO_BOTTOM", slots, new Random(7L));
        int prev = -1;
        boolean[] seen = new boolean[45];
        for (int i = 0; i < 10; i++) {
            int v = slots[i];
            assertFalse(seen[v]);
            seen[v] = true;
            int rank = SessionLayout.revealRank(v, 5);
            assertTrue(rank > prev, "TOP_TO_BOTTOM 必须按列优先递增: " + rank + " <= " + prev);
            prev = rank;
        }
    }

    @Test
    void randomRevealKeepsSameSetButShufflesOrder() {
        int[] slots = new int[45];
        SessionLayout.arrange(45, 12, 5, "SEQUENTIAL", "RANDOM", slots, new Random(99L));
        int[] first = Arrays.copyOf(slots, 12);
        int[] sorted = first.clone();
        Arrays.sort(sorted);
        assertArrayEquals(new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11}, sorted);
        // 固定种子结果稳定，且不是原序
        assertFalse(Arrays.equals(sorted, first));
    }

    @Test
    void arrangeIgnoresNonPositiveInputs() {
        int[] slots = {7, 7};
        SessionLayout.arrange(27, 0, 3, "RANDOM", "RANDOM", slots, new Random(1));
        SessionLayout.arrange(0, 3, 3, "RANDOM", "RANDOM", slots, new Random(1));
        SessionLayout.arrange(27, 3, 3, "RANDOM", "RANDOM", null, new Random(1));
        assertArrayEquals(new int[]{7, 7}, slots);
        assertEquals(1, SessionLayout.slotForIndex(3, 3, "TOP_TO_BOTTOM"));
        assertEquals(10, SessionLayout.slotForIndex(4, 3, "TOP_TO_BOTTOM"));
        assertEquals(3, SessionLayout.slotForIndex(3, 3, "other"));
        assertEquals(15, SessionLayout.revealRank(5, 3));
        assertEquals(43, SessionLayout.revealRank(35, 5));
    }

    @Test
    void currentItemProgressBoundsAndClamps() {
        assertEquals(0, SessionProgress.currentItemProgressPercent(0, 0, 1, 1000, 500, 0));
        assertEquals(0, SessionProgress.currentItemProgressPercent(3, 3, 1, 1000, 500, 0));
        assertEquals(0, SessionProgress.currentItemProgressPercent(3, 1, 0, 1000, 500, 0));
        assertEquals(0, SessionProgress.currentItemProgressPercent(3, 1, 1, 0, 500, 0));
        // 刚开始与时钟回退都至少显示 1%
        assertEquals(1, SessionProgress.currentItemProgressPercent(3, 0, 1, 1000, 0, 0));
        assertEquals(1, SessionProgress.currentItemProgressPercent(3, 0, 1, 1000, -50, 0));
        assertEquals(50, SessionProgress.currentItemProgressPercent(3, 1, 1, 1000, 1500, 1000));
        assertEquals(99, SessionProgress.currentItemProgressPercent(3, 1, 1, 1000, 999999, 1000));
    }

    @Test
    void overallProgressUsesTimeAndCapsUnfinishedAt99() {
        assertEquals(100, SessionProgress.overallProgressPercent(0, 0, 1000, 0));
        assertEquals(0, SessionProgress.overallProgressPercent(4, 0, 1000, 0));
        assertEquals(50, SessionProgress.overallProgressPercent(4, 2, 1000, 500));
        assertEquals(99, SessionProgress.overallProgressPercent(4, 3, 1000, 999999));
        assertEquals(100, SessionProgress.overallProgressPercent(4, 4, 1000, 1000));
        assertEquals(0, SessionProgress.overallProgressPercent(4, 0, 1000, -10));
        // 无总时长（0 件延迟）时退化为按件数比例
        assertEquals(75, SessionProgress.overallProgressPercent(4, 3, 0, 0));
        assertEquals(99, SessionProgress.overallProgressPercent(1000, 999, 0, 0));
        assertEquals(100, SessionProgress.overallProgressPercent(4, 5, 0, 0));
    }

    @Test
    void nextSlotProgressAtMatchesCeilingFormula() {
        assertEquals(Long.MAX_VALUE, SessionProgress.nextSlotProgressAt(0, 0, 1000));
        assertEquals(Long.MAX_VALUE, SessionProgress.nextSlotProgressAt(99, 0, 1000));
        assertEquals(Long.MAX_VALUE, SessionProgress.nextSlotProgressAt(50, 0, 0));
        assertEquals(610L, SessionProgress.nextSlotProgressAt(50, 100, 1000));
        assertEquals(1L, SessionProgress.nextSlotProgressAt(1, 0, 3));
        // 起点异常为负时回退到 0，避免永久不刷新
        assertEquals(0L, SessionProgress.nextSlotProgressAt(1, -100, 3));
        assertEquals(0L, SessionProgress.nextSlotProgressAt(2, -1, 1));
    }
}
