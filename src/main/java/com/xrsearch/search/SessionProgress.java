package com.xrsearch.search;

/**
 * 搜刮计时与进度的纯整数计算（不依赖 Bukkit）。
 * <p>
 * 这些公式决定了“当前格内百分比 / 底部整体百分比 / 下一次刷新时间点”，
 * 单独抽出来便于穷举边界（0 件、已完成、耗时极长、时钟回退等），
 * SearchSession 只负责把结果写进物品栏与 BossBar。
 */
final class SessionProgress {

    private SessionProgress() {
    }

    /**
     * 当前正在搜索的那一件战利品的独立百分比（1–99；不满足条件返回 0）。
     */
    static int currentItemProgressPercent(int totalItems, int revealed, int revealDelayCount,
                                          long currentItemDurationMillis,
                                          long elapsedMillis, long currentItemStartMillis) {
        if (totalItems <= 0 || revealed >= totalItems
                || revealDelayCount == 0 || currentItemDurationMillis <= 0L) {
            return 0;
        }
        long elapsedInItem = Math.max(0L, elapsedMillis - currentItemStartMillis);
        long percent = elapsedInItem * 100L / currentItemDurationMillis;
        return (int) Math.max(1L, Math.min(99L, percent));
    }

    /**
     * 底部整体进度：按整场真实耗时计算；未完成最高 99%，完成 100%。
     */
    static int overallProgressPercent(int totalItems, int revealed,
                                      long totalDurationMillis, long elapsedMillis) {
        if (totalItems <= 0) {
            return 100;
        }
        if (totalDurationMillis <= 0L) {
            return (int) Math.min(100L, Math.max(0L, (long) revealed * 100L / totalItems));
        }
        // 纯整数运算：耗时与总时长的比值最大只有几十万倍，乘 100 不会溢出 long；
        // 省掉每 4 tick 一次的双精度除法、类型转换和 Math.min(double)。
        long percent = elapsedMillis * 100L / totalDurationMillis;
        long capped = revealed >= totalItems ? 100L : 99L;
        return (int) Math.max(0L, Math.min(capped, percent));
    }

    /**
     * 下一次可能跨过整数百分比的时间点。
     * 百分比公式为 floor(elapsed * 100 / duration) 后再钳制到 1–99，
     * 因此下一次变化发生在 elapsed >= ceil((percent + 1) * duration / 100)。
     */
    static long nextSlotProgressAt(int percent, long currentItemStartMillis,
                                   long currentItemDurationMillis) {
        if (percent <= 0 || percent >= 99 || currentItemDurationMillis <= 0L) {
            return Long.MAX_VALUE;
        }
        long nextPercent = percent + 1L;
        long offset = (nextPercent * currentItemDurationMillis + 99L) / 100L;
        long target = currentItemStartMillis + offset;
        // 极端时钟/配置异常时宁可下一 tick 重新计算，也不要永久跳过刷新。
        return target >= currentItemStartMillis && target >= 0L ? target : 0L;
    }
}
