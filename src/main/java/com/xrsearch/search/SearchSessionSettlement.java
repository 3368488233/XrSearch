package com.xrsearch.search;

import com.xrsearch.XrSearch;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.Messages;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.loot.LootGranter;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.ProgressColor;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.hook.ItemsAdderHook;

/**
 * 一次搜刮会话。
 * <p>
 * 玩家右键搜刮点后创建，负责：
 * <ul>
 *   <li>打开搜刮界面（默认 27 格，超过 27 件时使用 45 格）</li>
 *   <li>按配置的速度逐格揭示战利品（三角洲式翻找）</li>
 *   <li>处理点击拾取、自动入包、关闭界面与移动打断</li>
 *   <li>结算金币、经验、命令、冷却、方块销毁</li>
 * </ul>
 * 同一时间每位玩家只能有一个会话。
 */
abstract class SearchSessionSettlement extends SearchSessionRenderer {

    /** 由具体会话实现：关闭界面并释放会话（Folia 区域线程语义由实现方保证）。 */
    protected abstract void closeInventory();

    /** 返回具体会话对象，供基类在收尾时交还给 SearchManager。 */
    protected abstract SearchSession self();

    /** 继续揭示队列中的下一件（由 SearchSession 实现）。 */
    protected abstract void revealNext();

    /** P0-03：首件奖励对玩家可见（入包或写入格子）之前，必须把 WAL 从 PAID 推进到 AWARDED。 */
    protected synchronized boolean ensureClaimAwarded() {
        if (claimOperationId == null || claimAwardedMarked) {
            return true;
        }
        if (ServerThreads.isServerThread()) {
            // P0-01：区域线程不得同步等待 ClaimJournal；首件揭示必须走 requestClaimAwardForReveal 的异步 fence。
            return false;
        }
        if (!claimAwardGuard.compareAndSet(false, true)) {
            return claimAwardedMarked;
        }
        boolean ok;
        try {
            ok = plugin.getStorage().markClaimAwardedNow(claimOperationId);
        } catch (Throwable failure) {
            ok = false;
            plugin.getLogger().warning("领取 WAL 标记 AWARDED 异常: " + failure.getMessage());
        }
        if (ok) {
            claimAwardedMarked = true;
        } else {
            claimAwardGuard.set(false);
            plugin.getLogger().warning("领取 WAL 标记 AWARDED 失败，已阻止发放奖励: op=" + claimOperationId);
        }
        return ok;
    }

    /** P0-03：冷却确实提交成功后，把 WAL 推进到 COMMITTED；重复调用幂等。 */
    protected synchronized boolean commitClaimSafely() {
        if (claimOperationId == null || claimCommitted) {
            return true;
        }
        if (ServerThreads.isServerThread()) {
            // P0-01：服务器线程只能走 commitClaimThen 的异步提交，不得同步等待 WAL。
            return false;
        }
        boolean ok;
        try {
            ok = plugin.getStorage().commitClaimNow(claimOperationId, System.currentTimeMillis());
        } catch (Throwable failure) {
            ok = false;
            plugin.getLogger().warning("领取 WAL 提交异常: " + failure.getMessage());
        }
        if (ok) {
            claimCommitted = true;
            claimAwardedMarked = true;
        } else {
            plugin.getLogger().warning("领取 WAL 提交失败，保留未决记录供重启恢复: op=" + claimOperationId);
        }
        return ok;
    }

    /** 未产生任何可见奖励就取消/失败：标记 ROLLED_BACK，避免恢复时误补冷却。 */
    protected synchronized void rollbackClaimSafely() {
        if (claimOperationId == null || claimCommitted || claimAwardedMarked
                || claimRecoveryDeferred || claimRefundUnconfirmed || claimRollbackRequested) {
            return;
        }
        claimRollbackRequested = true;
        if (ServerThreads.isServerThread()) {
            try {
                plugin.getStorage().rollbackClaimAsync(claimOperationId, new java.util.function.Consumer<Boolean>() {
                    @Override
                    public void accept(final Boolean ok) {
                        if (!Boolean.TRUE.equals(ok)) {
                            plugin.getLogger().warning("领取 WAL 异步回滚失败，保留未决记录供重启恢复: op="
                                    + claimOperationId);
                        }
                    }
                });
            } catch (Throwable failure) {
                plugin.getLogger().warning("领取 WAL 异步回滚异常: " + failure.getMessage());
            }
            return;
        }
        try {
            if (!plugin.getStorage().rollbackClaimNow(claimOperationId)) {
                plugin.getLogger().warning("领取 WAL 回滚返回失败: op=" + claimOperationId);
            }
        } catch (Throwable failure) {
            plugin.getLogger().warning("领取 WAL 回滚异常: " + failure.getMessage());
        }
    }

    /** P0-01：首件揭示前异步提交 AWARDED，成功回到玩家区域线程后才继续显示。 */
    protected void requestClaimAwardForReveal() {
        if (claimOperationId == null || claimAwardedMarked || claimAwardPending) {
            return;
        }
        claimAwardPending = true;
        final Thread origin = Thread.currentThread();
        try {
            plugin.getStorage().markClaimAwardedAsync(claimOperationId, new java.util.function.Consumer<Boolean>() {
                @Override
                public void accept(final Boolean ok) {
                    resumeOnPlayerRegion(origin, new Runnable() {
                        @Override
                        public void run() {
                            onClaimAwardResult(Boolean.TRUE.equals(ok));
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            claimAwardPending = false;
            plugin.getLogger().warning("提交领取 WAL AWARDED 异常: " + failure.getMessage());
            onClaimAwardResult(false);
        }
    }

    private void onClaimAwardResult(final boolean ok) {
        claimAwardPending = false;
        if (ended || finished) {
            return;
        }
        if (ok) {
            claimAwardedMarked = true;
            claimAwardGuard.set(true);
            // 回到玩家区域线程后再真正把首件物品写入界面/入包。
            revealNext();
            return;
        }
        claimAwardFailed = true;
        plugin.getLogger().warning("领取 WAL 标记 AWARDED 失败，奖励保持隐藏并保留未决记录供恢复: op="
                + claimOperationId);
        failClosedForClaimRecovery();
    }

    /** P0-01：AWARDED 异步失败时保持奖励隐藏、释放占位/点位锁，保留 PAID WAL 等恢复退款。 */
    protected void failClosedForClaimRecovery() {
        if (ended || finished) {
            return;
        }
        claimRecoveryDeferred = true;
        ended = true;
        cancelTaskSafely();
        closeDisplaySafely(false);
        closing = true;
        try {
            if (isViewing()) {
                player.closeInventory();
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:claim-fail-close", t);
        }
        try {
            plugin.getSearchManager().removeSession(player, self());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:claim-fail-remove", t);
        }
        try {
            releaseUnusedReservation();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:claim-fail-reservation", t);
        }
        releaseSessionReferences();
        try {
            if (player != null && player.isOnline()) {
                messages.send(player, "search.failed");
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:claim-fail-message", t);
        }
    }

    /** 把 WAL COMMITTED 异步提交；成功后才切回玩家区域线程发放额外奖励。 */
    protected void commitClaimThen(final Runnable afterPersist) {
        if (claimOperationId == null || claimCommitted || !ServerThreads.isServerThread()) {
            if (!commitClaimSafely()) {
                return;
            }
            runOnPlayer(afterPersist);
            return;
        }
        final Thread origin = Thread.currentThread();
        try {
            plugin.getStorage().commitClaimAsync(claimOperationId, System.currentTimeMillis(),
                    new java.util.function.Consumer<Boolean>() {
                        @Override
                        public void accept(final Boolean ok) {
                            resumeOnPlayerRegion(origin, new Runnable() {
                                @Override
                                public void run() {
                                    if (Boolean.TRUE.equals(ok)) {
                                        claimCommitted = true;
                                        claimAwardedMarked = true;
                                        runOnPlayer(afterPersist);
                                    } else {
                                        plugin.getLogger().warning("领取 WAL 异步提交失败，保留未决记录供重启恢复: op="
                                                + claimOperationId);
                                    }
                                }
                            });
                        }
                    });
        } catch (Throwable failure) {
            plugin.getLogger().warning("提交领取 WAL COMMITTED 异常: " + failure.getMessage());
        }
    }

    private void resumeOnPlayerRegion(final Thread origin, final Runnable action) {
        if (action == null) {
            return;
        }
        if (Thread.currentThread() == origin) {
            action.run();
            return;
        }
        try {
            Scheduler.TaskHandle handle = Scheduler.runFor(player, new Runnable() {
                @Override
                public void run() {
                    try {
                        action.run();
                    } catch (Throwable exception) {
                        plugin.getLogger().warning("领取 WAL 回调异常: " + exception.getMessage());
                    }
                }
            });
            if (handle == null || !handle.isScheduled()) {
                plugin.getLogger().warning("领取 WAL 回调无法切回玩家区域线程（玩家可能已退出），"
                        + "保留未决记录供恢复: op=" + claimOperationId);
            }
        } catch (Throwable failure) {
            plugin.getLogger().warning("领取 WAL 回调调度失败，保留未决记录供恢复: " + failure.getMessage());
        }
    }

    /** 把物品放进格子；任何单件异常都必须保证物品不丢失、会话能正常收尾。 */
    protected void placeRevealed(int slot, ItemStack item) {
        revealedFlags[slot] = true;
        // 玩家可见的第一件奖励出现前先持久化 AWARDED；失败则保持隐藏，不能绕过 WAL 发奖。
        if (!ensureClaimAwarded()) {
            lootSlotFlags[slot] = false;
            lootSlotNeedsCleanup = true;
            return;
        }
        if (autoCollect) {
            // 先做展示副本，再入包：Bukkit 的 Inventory#addItem 可能改写传入 ItemStack
            // 的数量（背包已满时留下剩余），如果先入包再取展示副本，格子里可能显示被削成
            // 0/剩余数量的物品。展示副本必须基于原始完整物品生成。
            ItemStack display = collectedDisplay(item);
            giveItem(item);
            if (remainingItems > 0) {
                remainingItems--;
            }
            try {
                if (inventory != null) {
                    // 自动入包也要把“搜到了什么”展示出来，否则所有格子都变成绿色占位，
                    // 玩家看不到战利品，三角洲式逐格开箱的反馈就丢了。
                    // 极少数第三方物品连基础展示副本都无法构造时，退回静态占位；
                    // 同时清掉战利品标记，完成清理时不会把静态占位误当成真实战利品留下。
                    if (display == null) {
                        lootSlotFlags[slot] = false;
                        lootSlotNeedsCleanup = true;
                        inventory.setItem(slot, staticUnknownItem);
                    } else {
                        inventory.setItem(slot, display);
                    }
                }
            } catch (Throwable exception) {
                plugin.getLogger().warning("写入自动拾取展示格失败: " + exception.getMessage());
                // 物品已经通过 giveItem() 发放，这一格不再需要保留战利品标记；
                // 清掉标记，完成清理时才能把残留的静态占位清空。
                lootSlotFlags[slot] = false;
                lootSlotNeedsCleanup = true;
            }
        } else {
            try {
                if (inventory == null) {
                    throw new IllegalStateException("inventory 已关闭");
                }
                inventory.setItem(slot, item);
                collectableFlags[slot] = true;
                collectableItems[slot] = item;
                collectableCount++;
            } catch (Throwable exception) {
                // 界面写入失败时退回背包/掉落，不能出现“计数已揭示、物品却消失”的情况。
                plugin.getLogger().warning("写入搜刮格失败，已改为直接发放: " + exception.getMessage());
                giveItem(item);
                if (remainingItems > 0) {
                    remainingItems--;
                }
                // 该格没有成功的战利品图标可展示，完成清理时会清空。
                lootSlotFlags[slot] = false;
                lootSlotNeedsCleanup = true;
            }
        }
        try {
            Compat.playSound(player, revealSound, 0.8F, 1.2F);
            if (settings.particlesEnabled && revealParticleLocation != null) {
                Compat.spawnParticle(revealParticleLocation, settings.revealParticle, 6,
                        0.3D, 0.3D, 0.3D, 0.02D);
            }
        } catch (Throwable exception) {
            // 表现层失败不能中断揭示/自动关闭。
            if (settings.debug) {
                plugin.getLogger().warning("揭示特效失败: " + exception.getMessage());
            }
        }
    }

    /** 全部揭示完毕 */
    protected void finishSearch() {
        if (finished || ended) {
            return;
        }
        finished = true;
        cancelTaskSafely();
        // 先落冷却再关闭经验条/发奖励：即使进度条关闭或第三方奖励 API 抛异常，
        // 这次搜刮也已计入冷却，不会因为异常被玩家重复刷取。
        // 先等待冷却/领奖记录真正持久化成功，回调回到玩家区域后再发金币/经验/命令；
        // 持久化失败时禁止发放额外奖励（物品已从界面取走，冷却由存储层重试/outbox 兜底）。
        final Runnable awardAfterPersist = new Runnable() {
            @Override
            public void run() {
                awardExtrasSafely();
            }
        };
        markLootedSafely(awardAfterPersist);
        closeDisplaySafely(true);

        try {
            Compat.playSound(player, finishSound, 1.0F, 1.0F);
            Compat.sendTitle(player, Text.color("&a&l搜索完成"),
                    Text.color("&7共找到 &e" + totalItems + " &7件物品"), 5, 40, 10);
            if (settings.particlesEnabled && finishParticleLocation != null) {
                Compat.spawnParticle(finishParticleLocation, settings.finishParticle, 20,
                        0.4D, 0.4D, 0.4D, 0.05D);
            }
        } catch (Throwable exception) {
            // 音效/标题/粒子只是表现层，不能阻断后续界面清理与自动关闭。
            plugin.getLogger().warning("播放搜刮完成特效失败: " + exception.getMessage());
        }

        try {
            if (table.isBreakBlock() || settings.breakBlockAfterLoot) {
                breakPointBlock();
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("移除搜刮点方块失败: " + exception.getMessage());
        }

        // 没有战利品的格子结束时保持空气，不再铺灰色分隔板：
        // 空格子从打开到完成都不应该出现玻璃，只有真正有物品的格子才有占位/战利品。
        // 即使某个 ItemStack 写入异常，也必须继续安排关闭，不能让玩家卡在已完成的界面里。
        try {
            if (inventory != null && lootSlotNeedsCleanup) {
                // 正常完成时所有实际格位都有战利品，needsCleanup=false，直接跳过整段扫描。
                // 只有空队列项/写入失败才可能有占位残留，此时按实际使用格位兜底清空。
                for (int i = 0; i < lootSlotCountUsed; i++) {
                    int slot = lootSlots[i];
                    if (!lootSlotFlags[slot]) {
                        inventory.setItem(slot, null);
                    }
                }
                lootSlotNeedsCleanup = false;
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("清理搜刮完成界面残留格失败: " + exception.getMessage());
        }

        // 第三方插件/保护逻辑可能清空格子但不触发点击；把确认已经空掉的记录回收，
        // 否则 remainingItems 永远大于 0，手动模式会卡在已完成的界面里。
        pruneMissingCollectables();

        long delay = autoCollect ? 40L : (remainingItems <= 0 ? 20L : -1L);
        if (delay >= 0L) {
            scheduleClose(delay);
        }
    }

    /** 清理“界面格子和备份都已为空”的残留记录；有备份时保留，交给关闭结算恢复。 */
    protected void pruneMissingCollectables() {
        if (inventory == null || collectableCount <= 0) {
            return;
        }
        for (int i = 0; i < lootSlotCountUsed; i++) {
            int slot = lootSlots[i];
            // 只检查“仍然待取”的格子。玩家已经正常取走的格子 collectableFlags 为 false，
            // 若这里仍按 lootSlotFlags 扣减，会把 remainingItems 重复减一，
            // 导致还有战利品时就误判“已取完”，LOSE 模式下甚至会把剩余物品吞掉。
            if (!collectableFlags[slot]) {
                continue;
            }
            try {
                if (ItemUtil.isAir(inventory.getItem(slot)) && ItemUtil.isAir(collectableItems[slot])) {
                    collectableFlags[slot] = false;
                    collectableItems[slot] = null;
                    lootSlotFlags[slot] = false;
                    if (collectableCount > 0) {
                        collectableCount--;
                    }
                    if (remainingItems > 0) {
                        remainingItems--;
                    }
                }
            } catch (Throwable exception) {
                // 单个格子读取失败不影响其余格子；保留该格记录更安全，但不能中断后续格子的清理。
                continue;
            }
        }
    }

    /** 取消计时任务，异常不能影响会话收尾。 */
    protected void cancelTaskSafely() {
        Scheduler.TaskHandle close = closeTask;
        if (close != null) {
            try {
                close.cancel();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:298", t);
                // 关闭任务可能已经自然执行
            }
            closeTask = null;
        }
        if (task != null) {
            try {
                task.cancel();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:306", t);
                // 任务可能已经自然结束
            }
            task = null;
        }
    }

    /** 关闭进度条；showComplete=false 时用于取消/下线，不把进度条刷成“完成”。 */
    protected void closeDisplaySafely(boolean showComplete) {
        if (display == null) {
            return;
        }
        if (showComplete) {
            try {
                display.update(1.0D, messages.get("search.finish",
                        "amount", String.valueOf(totalItems)));
                // BossBar 不占用玩家数据，完成后保留 100% 进度直到界面关闭；
                // 否则搜索刚结束血条就消失，玩家会误以为“显示没有/坏了”。
                if (display.keepsCompletionVisible()) {
                    return;
                }
            } catch (Throwable exception) {
                plugin.getLogger().warning("刷新搜索进度条失败: " + exception.getMessage());
            }
        }
        try {
            if (!showComplete) {
                // 取消/下线时动作栏不会随进度条对象消失，客户端会保留最后一帧约 2–3 秒；
                // 先发空文本清屏，避免关闭界面后底部仍残留“搜索中 19%”。
                display.clearActionBarNow();
            }
            // 必须在发放经验前关闭 XP 进度条：否则玩家在“100 级显示状态”下获得经验，
            // 关闭界面恢复经验时会把显示等级误算成真实收益。
            display.close();
        } catch (Throwable exception) {
            plugin.getLogger().warning("关闭搜索进度条失败: " + exception.getMessage());
        } finally {
            display = null;
        }
    }

    /** 记录冷却；存储层异常不能影响界面清理。 */
    protected void markLootedSafely() {
        markLootedSafely(null);
    }

    /**
     * 记录冷却并在持久化成功后执行 afterPersist；afterPersist 始终回到玩家区域线程执行。
     * 重复调用或写入失败不会执行奖励回调。
     */
    protected void markLootedSafely(final Runnable afterPersist) {
        if (point == null) {
            runOnPlayer(afterPersist);
            return;
        }
        if (!cooldownDone.compareAndSet(false, true)) {
            return;
        }
        final String reservation = reservationId;
        final boolean hasReservation = reservation != null
                && reservationOwner != null && reservationKey != null;
        if (hasReservation) {
            reservationSubmitted = true;
        }
        final java.util.function.Consumer<Boolean> completion;
        if (afterPersist == null && !hasReservation && claimOperationId == null) {
            completion = null;
        } else {
            completion = new java.util.function.Consumer<Boolean>() {
                @Override
                public void accept(Boolean ok) {
                    if (!Boolean.TRUE.equals(ok)) {
                        plugin.getLogger().warning("搜刮冷却持久化失败，已禁止发放本次额外奖励: 玩家="
                                + (player == null ? "null" : player.getName()));
                        return;
                    }
                    // 冷却落库成功后才提交 WAL；提交失败时记录保持 AWARDED，由启动恢复幂等补写。
                    commitClaimThen(afterPersist);
                }
            };
        }
        try {
            // 使用会话创建时绑定的表，而不是 point 当前可能被重载/改绑后的表。
            if (hasReservation) {
                plugin.getSearchManager().markLooted(point, player, table,
                        reservation, reservationOwner, reservationKey, completion);
            } else if (completion != null) {
                plugin.getSearchManager().markLooted(point, player, table,
                        null, null, null, completion);
            } else {
                plugin.getSearchManager().markLooted(point, player, table);
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("记录搜刮冷却失败: " + exception.getMessage());
        }
    }

    private void runOnPlayer(final Runnable action) {
        if (action == null) {
            return;
        }
        try {
            Scheduler.runFor(player, new Runnable() {
                @Override
                public void run() {
                    try {
                        action.run();
                    } catch (Throwable exception) {
                        plugin.getLogger().warning("搜刮结算回调异常: " + exception.getMessage());
                    }
                }
            });
        } catch (Throwable exception) {
            // 调度器不可用时退回当前线程；奖励发放本身有异常保护。
            try {
                action.run();
            } catch (Throwable inner) {
                plugin.getLogger().warning("搜刮结算回调异常: " + inner.getMessage());
            }
        }
    }

    /** 退还开箱花费并回滚未产生可见奖励的 WAL；退款未确认成功时保留未决记录待恢复。 */
    protected void refundCostSafely() {
        if (cost > 0.0D) {
            if (!refundDone.compareAndSet(false, true)) {
                return;
            }
            boolean refunded = false;
            if (VaultHook.isEnabled()) {
                try {
                    refunded = VaultHook.deposit(player, cost);
                    if (!refunded) {
                        plugin.getLogger().warning("退还搜刮花费失败，玩家: " + player.getName()
                                + "，金额: " + cost);
                    }
                } catch (Throwable exception) {
                    plugin.getLogger().warning("退还搜刮花费异常: " + exception.getMessage());
                }
            } else {
                plugin.getLogger().warning("退还搜刮花费时 Vault 未启用，保留未决记录待恢复: 玩家="
                        + player.getName() + " 金额=" + cost);
            }
            if (!refunded) {
                claimRefundUnconfirmed = true;
                return;
            }
        }
        rollbackClaimSafely();
    }

    /** 发奖；第三方命令/经济 API 异常不能阻断后续清理。 */
    protected void awardExtrasSafely() {
        if (!awardDone.compareAndSet(false, true)) {
            return;
        }
        if (!ensureClaimAwarded()) {
            return;
        }
        try {
            awardExtras();
        } catch (Throwable exception) {
            plugin.getLogger().warning("发放搜刮额外奖励失败: " + exception.getMessage());
        }
    }

    /** 安排关闭；玩家区域调度器不可用时立即关闭，避免已完成界面永久停留。 */
    protected void scheduleClose(long delayTicks) {
        if (closeScheduled) {
            return;
        }
        closeScheduled = true;
        final Scheduler.TaskHandle handle;
        try {
            handle = Scheduler.runLaterFor(player, new Runnable() {
                @Override
                public void run() {
                    closeTask = null;
                    closeInventory();
                }
            }, delayTicks);
        } catch (Throwable exception) {
            closeInventory();
            return;
        }
        if (handle == null || handle.isCancelled()) {
            // Folia 玩家区域已销毁/实体调度器不可用：当前仍在玩家区域线程，直接兜底关闭。
            closeInventory();
            return;
        }
        closeTask = handle;
    }

    /** 发放金币、经验与命令奖励 */
    protected void awardExtras() {
        double money = rewardMoney;
        if (money > 0 && VaultHook.isEnabled()) {
            try {
                if (!VaultHook.deposit(player, money)) {
                    plugin.getLogger().warning("发放金币奖励失败（经济插件返回 false），玩家: "
                            + player.getName() + "，金额: " + money);
                }
            } catch (Throwable exception) {
                plugin.getLogger().warning("发放金币奖励异常，玩家: " + player.getName()
                        + "，金额: " + money + "，原因: " + exception.getMessage());
            }
        }
        int exp = rewardExp;
        if (exp > 0) {
            try {
                player.giveExp(exp);
            } catch (Throwable exception) {
                plugin.getLogger().warning("发放经验奖励失败: " + exception.getMessage());
            }
        }
        LootGranter.runCommands(plugin, player, rewardCommands);
        LootGranter.sendMessages(player, rewardMessages);
    }

    /** 把搜刮点方块移除 */
    protected void breakPointBlock() {
        if (point == null) {
            return;
        }
        // 玩家可能已经走出很远；Folia 下必须回到方块所属区域线程再修改方块。
        Location location = point.toLocation();
        if (Compat.isFolia() && location != null && location.getWorld() != null) {
            boolean scheduled = Scheduler.runAt(location, new Runnable() {
                @Override
                public void run() {
                    breakPointBlockNow();
                }
            });
            if (!scheduled && settings.debug) {
                plugin.getLogger().warning("无法调度移除搜刮点方块，区域已失效: " + point.key());
            }
            return;
        }
        breakPointBlockNow();
    }

    protected void breakPointBlockNow() {
        if (point == null) {
            return;
        }
        if (point.isVirtual()) {
            // 只有 CE / IA 自动绑定的虚拟点才允许移除方块；
            // 预览点的坐标可能是玩家脚下，不能因为表开了 break-block 就误删无关方块。
            String key = point.key() == null ? "" : point.key();
            if (!key.startsWith("ce:") && !key.startsWith("ia:")) {
                return;
            }
            Location virtualLocation = point.toLocation();
            if (virtualLocation == null || virtualLocation.getBlock() == null) {
                return;
            }
            Block virtualBlock = virtualLocation.getBlock();
            if (key.startsWith("ce:")) {
                if (!CraftEngineHook.removeCustomBlock(virtualBlock)
                        && CraftEngineHook.isCustomBlock(virtualBlock)) {
                    // 只有确认还是 CE 自定义方块时才兜底置空气，
                    // 防止玩家在搜刮期间把方块换成普通方块后被误删。
                    virtualBlock.setType(Material.AIR);
                }
            } else if (ItemsAdderHook.isCustomBlock(virtualBlock)) {
                // ItemsAdder 没有稳定的反射移除 API；确认仍是 IA 方块后再置空气
                virtualBlock.setType(Material.AIR);
            }
            // CE/IA 方块已经不是搜刮点，清掉虚拟键，避免 virtual-tables 随方块数量增长。
            plugin.getSearchManager().forgetVirtual(key);
            return;
        }
        try {
            Location location = point.toLocation();
            if (location != null && location.getBlock() != null) {
                Block block = location.getBlock();
                // 搜刮期间点位可能被管理员解绑并重新绑定到新对象；旧会话不能误删新点位。
                if (plugin.getSearchManager().getPoint(block) != point) {
                    return;
                }
                if (!CraftEngineHook.removeCustomBlock(block)) {
                    block.setType(Material.AIR);
                }
                // 完成流程中本会话仍占着点位锁；普通 unlinkPoint 会拒绝“正在搜刮”，
                // 导致方块已空气但 points.yml 仍保留点位。使用会话专用入口精确移除。
                plugin.getSearchManager().unlinkPointAfterSession(point);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:582", t);
            // 忽略
        }
    }

    /** 结束路径的兜底：Folia 全局线程/玩家已离线时读取背包可能失败，但清理不能中断。 */
    protected void settleRemainingItemsSafely() {
        if (!leftoverDone.compareAndSet(false, true)) {
            return;
        }
        try {
            handleRemainingItems();
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("结算剩余战利品失败: " + exception.getMessage());
            }
        }
    }

    /** 处理尚未拿走的物品（只结算已经翻出来的战利品，未翻出的不补偿） */
    protected void handleRemainingItems() {
        if (collectableCount <= 0) {
            return;
        }
        List<ItemStack> leftovers = new ArrayList<ItemStack>(collectableCount);
        for (int i = 0; i < lootSlotCountUsed; i++) {
            int slot = lootSlots[i];
            if (!collectableFlags[slot]) {
                continue;
            }
            collectableFlags[slot] = false;
            ItemStack item = null;
            try {
                item = inventory == null ? null : inventory.getItem(slot);
            } catch (Throwable exception) {
                if (settings.debug) {
                    plugin.getLogger().warning("读取结束界面物品失败: " + exception.getMessage());
                }
            }
            if (ItemUtil.isAir(item)) {
                item = collectableItems[slot];
            }
            collectableItems[slot] = null;
            if (!ItemUtil.isAir(item)) {
                leftovers.add(item);
            }
        }
        // 注意：waitingItems 里是尚未揭示的奖品，中途取消不能发给玩家，
        // 否则“点一格再关界面”就能拿走整箱战利品。
        collectableCount = 0;
        if (leftovers.isEmpty()) {
            return;
        }
        String action = settings.closeAction;
        if ("DROP".equals(action)) {
            for (ItemStack item : leftovers) {
                dropItem(item);
            }
            return;
        }
        if ("LOSE".equals(action)) {
            return;
        }
        // AUTO：自动收入背包
        for (ItemStack item : leftovers) {
            giveItem(item);
        }
    }

    protected void dropItem(ItemStack item) {
        if (ItemUtil.isAir(item)) {
            return;
        }
        try {
            player.getWorld().dropItemNaturally(player.getLocation(), item);
        } catch (Throwable exception) {
            // 掉落是最后一道保险；失败时至少留下可定位的日志，不能静默吞掉物品。
            plugin.getLogger().warning("掉落搜刮物品失败（玩家 " + player.getName()
                    + "，物品 " + item.getType() + " x" + item.getAmount() + "）: "
                    + exception.getMessage());
        }
    }

    /** 给玩家物品，背包满了就掉在地上 */
    protected void giveItem(ItemStack item) {
        if (item == null) {
            return;
        }
        boolean full = false;
        try {
            HashMap<Integer, ItemStack> leftover = player.getInventory().addItem(item);
            if (leftover != null && !leftover.isEmpty()) {
                full = true;
                for (ItemStack rest : leftover.values()) {
                    dropItem(rest);
                }
            }
        } catch (Throwable exception) {
            // 单件物品异常不能中断整场搜刮；至少把它掉在玩家脚下，避免凭空消失。
            plugin.getLogger().warning("发放搜刮物品失败: " + exception.getMessage());
            dropItem(item);
            return;
        }
        if (full) {
            // 提示消息属于表现层，必须放在物品发放之后单独兜底；
            // 否则消息 API 抛异常会进入上面的 catch，把已经入包的物品再掉一份。
            try {
                messages.send(player, "search.cancelled-full");
            } catch (Throwable exception) {
                if (settings.debug) {
                    plugin.getLogger().warning("发送背包已满提示失败: " + exception.getMessage());
                }
            }
        }
    }


    /** 玩家当前打开的界面是否仍是本次会话的界面 */
    protected boolean isViewing() {
        if (player == null || !player.isOnline()) {
            return false;
        }
        try {
            InventoryHolder topHolder =
                    player.getOpenInventory().getTopInventory().getHolder();
            return topHolder instanceof SearchHolder
                    && ((SearchHolder) topHolder).getSession() == this;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:709", t);
            return false;
        }
    }

    /** 无提示地结束会话；下线/插件关闭时也要结算，避免退出界面逃避冷却 */
    public void endQuietly() {
        try {
            boolean viewing = false;
            if (!closing) {
                try {
                    viewing = isViewing();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:721", t);
                    // 玩家已下线或当前线程不能读取界面时忽略
                }
            }
            if (viewing) {
                // 意外异常/重载兜底：界面还开着但没有任务时，主动关闭本会话界面，
                // 不能把玩家留在一个不会再响应的 GUI 里。
                closing = true;
                try {
                    player.closeInventory();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:731", t);
                    // Folia 全局线程/玩家已下线时忽略，由服务端最终清理
                }
            }
            cancelTaskSafely();
            closeDisplaySafely(false);
            if (!ended && !finished) {
                if (revealed > 0) {
                    // 下线/关服时尚未搜完：只结算已翻出的物品，不补发完成奖励。
                    markLootedSafely();
                    settleRemainingItemsSafely();
                } else {
                    // 尚未搜到东西，按取消处理退还花费
                    refundCostSafely();
                }
            } else if (!ended) {
                // 已完成但界面还没关闭时玩家下线：把尚未拿走的战利品按 close-action 结算
                settleRemainingItemsSafely();
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("结束搜刮会话时发生异常: " + exception.getMessage());
        } finally {
            // 会话必须进入终态并释放点位锁；清理异常不能让 sessions / pointLocks 永久残留。
            ended = true;
            try {
                plugin.getSearchManager().removeSession(player, self());
            } catch (Throwable exception) {
                plugin.getLogger().warning("移除搜刮会话失败: " + exception.getMessage());
            }
            try {
                releaseUnusedReservation();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:762", t);
                // 占位会按 TTL 过期
            }
            if (!claimRecoveryDeferred && !claimRefundUnconfirmed
                    && !claimAwardedMarked && !claimCommitted) {
                rollbackClaimSafely();
            }
            releaseSessionReferences();
        }
    }

    /**
     * 会话进入终态后主动断开对物品与界面的引用。
     * <p>
     * 正常情况下整个会话对象会被回收，但第三方插件若还持有 {@code SearchHolder}
     * 或旧 Inventory，这些引用会把几十个 ItemStack 一起吊住；主动置空可以缩短滞留时间。
     * 方法必须可重入：取消、重载、下线可能各触发一次收尾。
     */
    protected void releaseSessionReferences() {
        try {
            Arrays.fill(waitingItems, null);
            Arrays.fill(waitingQualities, null);
            waitingCount = 0;
            waitingIndex = 0;
            Arrays.fill(collectableItems, null);
            Arrays.fill(collectableFlags, false);
            collectableCount = 0;
            lootSlotCountUsed = 0;
            lootSlotNeedsCleanup = false;
            lootCursor = 0;
            staticUnknownItem = null;
            inventory = null;
            display = null;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionSettlement.java:794", t);
            // 释放引用失败不影响会话已经进入终态
        }
    }
}
