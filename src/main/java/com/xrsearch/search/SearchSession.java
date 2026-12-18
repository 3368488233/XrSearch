package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.Messages;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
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
import java.util.concurrent.ThreadLocalRandom;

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
public class SearchSession extends SearchSessionSettlement {

    public SearchSession(XrSearchContext plugin, Player player, SearchPoint point, LootTable table,
                         RollResult result, double cost) {
        this.plugin = plugin;
        this.player = player;
        this.point = point;
        this.table = table;
        this.settings = plugin.getSettings();
        this.messages = plugin.getMessages();
        this.slotProgress = plugin.getSlotProgress();
        this.slotProgressEnabled = settings.slotProgressEnabled;
        this.cost = cost;
        // 外部事件可能直接往 items/qualities 里塞数据，入口再校正一次，保证最多 45 件且品质一一对应。
        result.normalize();
        this.rewardMoney = result.getMoney();
        this.rewardExp = result.getExp();
        for (String command : result.getCommands()) {
            if (rewardCommands.size() >= RollResult.MAX_COMMANDS) {
                break;
            }
            rewardCommands.add(command);
        }
        for (String message : result.getMessages()) {
            if (rewardMessages.size() >= RollResult.MAX_MESSAGES) {
                break;
            }
            rewardMessages.add(message);
        }
        int usable = Math.min(RollResult.MAX_ITEMS, result.getItems().size());
        for (int i = 0; i < usable; i++) {
            ItemStack item = result.getItems().get(i);
            if (item == null) {
                continue;
            }
            if (waitingCount >= waitingItems.length) {
                break;
            }
            // 事件监听器可能保留 RollResult 并在异步线程继续改物品；会话使用独立副本。
            // 复制失败时宁可跳过这一件，也不能把外部可变引用直接放进会话，
            // 否则监听器事后改数量/清空物品会让界面与计数永久不一致。
            ItemStack copy = ItemUtil.copy(item);
            if (copy == null) {
                continue;
            }
            waitingItems[waitingCount] = copy;
            String quality = i < result.getItemQualities().size()
                    ? result.getItemQualities().get(i) : "COMMON";
            waitingQualities[waitingCount] = quality == null || quality.trim().isEmpty()
                    ? "COMMON" : quality;
            waitingCount++;
        }
        this.totalItems = waitingCount;
        this.lootSlotCount = this.totalItems <= 27 ? 27 : 45;
        this.slotRows = Math.max(1, this.lootSlotCount / 9);
        this.remainingItems = totalItems;
        this.autoCollect = settings.autoCollect || table.isAutoLoot();
        this.startLocation = player.getLocation().clone();
        this.cancelMoveDistanceSquared = settings.cancelMoveDistance > 0.0D
                ? settings.cancelMoveDistance * settings.cancelMoveDistance : 0.0D;
        this.startWorld = this.startLocation.getWorld();
        this.checkLocation = new Location(this.startWorld, 0.0D, 0.0D, 0.0D);
        this.effectLocation = point.toLocation();
        this.revealParticleLocation = effectLocation == null ? null : effectLocation.clone().add(0.0D, 0.6D, 0.0D);
        this.finishParticleLocation = effectLocation == null ? null : effectLocation.clone().add(0.0D, 0.8D, 0.0D);

        long searchMillis = table.effectiveSearchMillis(settings);
        this.speedMultiplier = Math.max(0.1D, settings.speedMultiplier(player));
        // 品质驱动：基础每件耗时 = 整表耗时 / 件数，再乘该件品质倍数；
        // 全局品质表为空但单表写了 quality-speeds 时也必须走品质模式，
        // 否则单表覆盖会被旧式固定间隔悄悄忽略。
        long baseGap;
        boolean qualityMode = !settings.qualitySpeeds.isEmpty() || table.hasQualitySpeeds();
        if (!qualityMode) {
            baseGap = Math.max(50L, settings.revealInterval * 50L);
        } else {
            baseGap = Math.max(50L, searchMillis / Math.max(1, totalItems));
        }
        long total = 0L;
        for (int i = 0; i < totalItems; i++) {
            String quality = waitingQualities[i] == null ? "COMMON" : waitingQualities[i];
            long delay = Math.round(baseGap * table.qualityMultiplier(quality, settings) / speedMultiplier);
            delay = Math.max(50L, delay);
            revealDelays[revealDelayCount++] = delay;
            total += delay;
        }
        this.totalDurationMillis = total;
        this.nextRevealAt = revealDelayCount == 0 ? Long.MAX_VALUE : revealDelays[0];
        // 三条音效在会话生命周期内不会变，构造时解析一次，避免每 20 tick 重复查配置。
        this.tickSound = settings.sound("tick");
        this.revealSound = settings.sound("reveal");
        this.finishSound = settings.sound("finish");
    }

    // ============================================================
    //  开始
    // ============================================================

    /** 表级 sound 只覆盖开箱音效；其余音效继续使用全局配置 */
    private String sound(String key) {
        if ("start".equals(key) && table.getSound() != null && !table.getSound().trim().isEmpty()) {
            return table.getSound().trim();
        }
        return settings.sound(key);
    }

    /** 打开界面并启动搜索 */
    public void open() {
        SearchHolder holder = new SearchHolder(this);
        inventory = Bukkit.createInventory(holder, lootSlotCount,
                Text.color("&f" + Text.clipPlain(table.plainName(), 32)));
        topInventorySize = inventory.getSize();
        holder.setInventory(inventory);

        // 先决定本次真正会出物品的格子，再只给这些格子铺“搜索中”占位。
        // 没有物品的格子必须保持空气：否则 27 格只有 5 件时，玩家会误以为
        // 另外 22 格也有东西，视觉上也不符合“有物品才有玻璃”的规则。
        // 同一个 ItemStack 可以安全地放进多个槽位：Bukkit 写入时会复制，
        // 而且这里从不原地修改 unknown，省掉最多 45 次 clone。
        staticUnknownItem = buildUnknownItem(0);
        arrangeLootSlots();
        for (int i = 0; i < lootSlotCountUsed; i++) {
            inventory.setItem(lootSlots[i], staticUnknownItem);
        }
        lastProgressSlot = -1;
        lastSlotProgressPercent = 0;
        lastSlotProgressRevealed = -1;
        // 打开前不需要在未显示的物品栏里先画一次 1%：openInventory 之后还会
        // 重置计时并刷新一次。这里省掉一次进度物品构建和一次无意义 setItem。
        if (settings.debug) {
            plugin.getLogger().info("[调试] 搜刮会话: 玩家=" + player.getName() + " 表=" + table.getName()
                    + " 件数=" + totalItems + " 总耗时=" + totalDurationMillis + "ms");
        }
        player.openInventory(inventory);
        // 保护类插件可能取消 InventoryOpenEvent。此时自定义界面没有真正打开，
        // 若不检查仍会继续抽奖并发放物品，等于绕过只监听 InventoryOpenEvent 的保护。
        if (!isViewing()) {
            throw new IllegalStateException("搜刮界面被其他插件拒绝打开");
        }
        // 从玩家真正看见界面开始计时，避免高负载下第一格一打开就跳到 20%、30%。
        resetProgressClock();
        if (slotProgressEnabled) {
            refreshSlotProgress();
        }
        Compat.playSound(player, sound("start"), 1.0F, 1.0F);
        boolean hasCustomStart = table.getSound() != null && !table.getSound().trim().isEmpty();
        if (settings.sounds.containsKey("start") || hasCustomStart) {
            Compat.sendTitle(player, Text.color("&e正在搜索"),
                    table.coloredName(), 5, 40, 10);
        }

        // NONE 时连 ProgressDisplay 对象都不创建；原版容器界面会遮挡所有 HUD，
        // 这个分支既省掉每会话一次对象分配，也避免无效的 update/close 调用。
        if (!"NONE".equalsIgnoreCase(settings.progressDisplay)) {
            display = new ProgressDisplay(player, settings);
            updateDisplay(0.0D);
        }
        lastDisplayedRevealed = 0;
        lastDisplayedProgressPercent = 0;

        task = Scheduler.runTimerFor(player, new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 1L, 1L);
        if (task == null || task.isCancelled()) {
            // Folia 玩家实体调度器不可用时 runTimerFor 返回空句柄。
            // 此时界面已经打开但没有 tick，必须立刻抛错，让 startSearch 回滚退款并关闭界面。
            throw new IllegalStateException("无法启动搜刮计时任务");
        }
    }

    /**
     * 计算本会话的战利品格位。
     * <p>
     * slot-placement 决定“物品摆在哪些格子”：RANDOM 从全部格位中随机抽，
     * SEQUENTIAL 从左上角开始取。reveal-order 只决定这些格子按什么顺序亮起，
     * 因此默认配置下物品位置是散的，但揭晓仍然是从左到右，和 PhatLoots-Advanced 的观感一致。
     */
    private void arrangeLootSlots() {
        lootSlotCountUsed = 0;
        lootSlotNeedsCleanup = false;
        Arrays.fill(lootSlotFlags, false);
        int count = Math.min(totalItems, lootSlotCount);
        if (count <= 0) {
            return;
        }
        // 摆放与揭示顺序交给纯 Java 的 SessionLayout：方便固定种子单测，也避免
        // SearchSession 继续膨胀。ThreadLocalRandom 是 Random 子类，随机流语义不变。
        SessionLayout.arrange(lootSlotCount, count, slotRows,
                settings.slotPlacement, settings.revealOrder, lootSlots,
                ThreadLocalRandom.current());
        lootSlotCountUsed = count;
        for (int i = 0; i < count; i++) {
            lootSlotFlags[lootSlots[i]] = true;
        }
    }


    /**
     * 重置本次会话的计时基准。只在界面真正打开后调用；第一件战利品的时长
     * 与 revealDelays[0] 对齐，后续由 scheduleNext() 接管。
     */
    private void resetProgressClock() {
        ticks = 0;
        elapsedMillis = 0L;
        lastDisplayedProgressPercent = 0;
        startNanos = System.nanoTime();
        currentItemStartMillis = 0L;
        currentItemDurationMillis = revealDelayCount == 0 ? 0L : revealDelays[0];
        nextRevealAt = revealDelayCount == 0 ? Long.MAX_VALUE : revealDelays[0];
        nextSlotProgressAtMillis = 0L;
    }






    // ============================================================
    //  每 tick 逻辑
    // ============================================================

    private void tick() {
        // 单个会话的意外异常不能把计时任务变成“僵尸任务”：记录并安静结束，
        // 让玩家可以重新打开，也避免服务端日志被每 tick 刷屏。
        try {
            tickInternal();
        } catch (Throwable exception) {
            // 虚拟机错误/线程强制终止不属于可恢复的业务异常，不能被当成普通会话失败吞掉。
            // 这两种错误必须向上抛给服务端，让进程/线程按原语义退出；其余异常继续安静收尾。
            if (exception instanceof VirtualMachineError) {
                throw (VirtualMachineError) exception;
            }
            // ThreadDeath 在 JDK 20+ 被标记为 deprecated for removal，改用类名判断避免编译告警，
            // 同时保持原语义：线程强制终止错误必须继续向上抛出，不能被吞掉。
            if ("java.lang.ThreadDeath".equals(exception.getClass().getName())) {
                throw (Error) exception;
            }
            if (settings.debug) {
                plugin.getLogger().warning("搜刮会话 tick 异常: " + exception);
            }
            endQuietly();
        }
    }

    private void tickInternal() {
        if (ended) {
            return;
        }
        // 玩家把界面关掉了
        if (player == null || !player.isOnline()) {
            endQuietly();
            return;
        }
        // 注意：部分服务端（尤其 1.8）每次 getOpenInventory() 返回的视图/包装对象
        // 不一定是同一个实例，不能直接用 != 比较 Inventory 对象，
        // 这里改为比较持有者，既稳又不会误判。
        //
        // 每秒 20 次 getOpenInventory() 会为每一次检查创建/包装视图对象，是稳定期最大的
        // 单笔开销。正常关界面一定会触发 InventoryCloseEvent（handleClose 立即结算），
        // 逐 tick 检查只是防“第三方插件静默换掉界面”的兜底，因此每 4 tick 校验一次：
        // 兜底延迟最多 200ms，视图/包装对象的创建次数直接降到原来的四分之一。
        if ((ticks & 3) == 0 && !isViewing()) {
            handleExternalClose();
            return;
        }
        // 移动打断：复用 Location，世界引用比较，平方距离比较，避免每 tick 分配对象和 sqrt。
        // 每 2 tick 检查一次即可覆盖正常的走位/传送；把 getLocation 调用减半，
        // 100 人同时搜刮时每秒少 1000 次位置读取，同时最晚 100ms 内仍会取消。
        if (cancelMoveDistanceSquared > 0.0D && startWorld != null && (ticks & 1) == 0) {
            player.getLocation(checkLocation);
            if (checkLocation.getWorld() != startWorld) {
                // 跨世界传送同样属于“离开搜刮点”，不能因为坐标距离比较跳过检查。
                cancel("search.cancelled-move");
                return;
            }
            if (checkLocation.distanceSquared(startLocation) > cancelMoveDistanceSquared) {
                cancel("search.cancelled-move");
                return;
            }
        }

        ticks++;
        elapsedMillis = (System.nanoTime() - startNanos) / 1000000L;

        // 到点先揭示，再刷新格内进度：揭示发生在同一 tick 时，不需要先把
        // 即将被战利品替换的旧格写成 99%，可少一次缓存查找和一次 setItem。
        // revealNext() 不再自行刷新；本方法在揭示后统一刷新新的活动格。
        if (revealed < totalItems && elapsedMillis >= nextRevealAt) {
            revealNext();
        }

        // 只刷新当前正在搜索的格位；关闭格内进度时连方法入口都不进入。
        if (slotProgressEnabled) {
            refreshSlotProgress();
        }

        // 整体进度每 4 tick 最多刷新一次（约 5 次/秒），且只在整数百分比变化时写 HUD。
        // 旧版只在“揭晓数量变化”时更新，5 件表的底部进度会从 0% 直接跳到 20%；
        // 当前格数字却在连续走，玩家会误以为刷新坏了。这里用真实耗时计算整体进度，
        // 与当前格数字同时推进（口径分别是整场与单件），也不会每 tick 都创建进度条字符串。
        //
        // 关闭 HUD（progress-display: NONE）时完全不计算整体百分比：
        // 这条分支常见于只用格内数字的服务器，避免每 tick 做一次除法。
        boolean revealChanged = revealed != lastDisplayedRevealed;
        if (display != null && ((ticks & 3) == 0 || revealChanged)) {
            int overallPercent = overallProgressPercent();
            if (revealChanged || overallPercent != lastDisplayedProgressPercent) {
                updateDisplay(overallPercent / 100.0D);
                lastDisplayedProgressPercent = overallPercent;
            }
        }
        // 即使没有 HUD，也要记下已揭晓数量，避免之后切换显示模式时误触发一整轮刷新。
        if (revealChanged) {
            lastDisplayedRevealed = revealed;
        }
        if (ticks % 20 == 0) {
            Compat.playSound(player, tickSound, 0.35F, 1.0F);
        }

        if (revealed >= totalItems && !finished) {
            finishSearch();
        }
    }


    // ============================================================
    //  揭示
    // ============================================================

    /** 揭示下一件 */
    protected void revealNext() {
        if (waitingIndex >= waitingCount) {
            return;
        }
        int slot = nextFreeLootSlot();
        if (slot < 0) {
            return;
        }
        // P0-01：区域线程不得同步写 ClaimJournal；首件揭示先异步提交 AWARDED，
        // 成功回到区域线程后再继续揭示，失败保持隐藏并走恢复。
        if (claimOperationId != null && !claimAwardedMarked && ServerThreads.isServerThread()) {
            if (!claimAwardFailed && !claimAwardPending) {
                requestClaimAwardForReveal();
            }
            return;
        }
        ItemStack item = waitingItems[waitingIndex];
        // 及时断开已完成队列对物品的强引用；即使第三方插件仍持有会话，也不会把
        // 已经揭示/发放的物品副本一直吊在内存里。
        waitingItems[waitingIndex] = null;
        waitingIndex++;
        if (item == null) {
            // 构造阶段已过滤 null；这里只做防御：极端损坏数据按“已揭示”推进，
            // 绝不能因为一个空队列项让会话永久停留在未完成状态。
            // 该格没有真实战利品，必须清掉占位与战利品标记，结束时不会留下假物品。
            revealedFlags[slot] = true;
            lootSlotFlags[slot] = false;
            try {
                if (inventory != null) {
                    inventory.setItem(slot, null);
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSession.java:403", t);
                // 界面清理失败也不能阻断后续揭示；占位可能仍在，完成态需要兜底清空。
                lootSlotNeedsCleanup = true;
            }
            revealed++;
            scheduleNext();
            return;
        }
        // 先计数再产生任何副作用：自动入包后若 setItem 抛异常，会话收尾必须按
        // “已经揭示过”结算冷却，否则玩家可以保留物品又拿到全额退款。
        revealed++;
        placeRevealed(slot, item);
        if (settings.debug) {
            plugin.getLogger().info("[调试] 揭示第 " + revealed + " 件: " + item.getType()
                    + " x" + item.getAmount() + " -> 槽位 " + slot);
        }
        scheduleNext();
    }


    /** 安排下一条揭晓时间 */
    private void scheduleNext() {
        if (revealed >= totalItems || revealDelayCount == 0) {
            currentItemDurationMillis = 0L;
            nextRevealAt = Long.MAX_VALUE;
            return;
        }
        int index = Math.min(revealed, revealDelayCount - 1);
        currentItemStartMillis = elapsedMillis;
        currentItemDurationMillis = Math.max(1L, revealDelays[index]);
        nextRevealAt = currentItemStartMillis + currentItemDurationMillis;
    }



    // ============================================================
    //  结束
    // ============================================================












    /**
     * 中断搜索。
     *
     * @param messagePath 提示消息路径
     */
    public void cancel(String messagePath) {
        if (ended) {
            return;
        }
        if (finished) {
            // 已完成但界面仍停在场上的会话（例如玩家一直不关闭）也必须能被重载/插件关闭。
            // 此时奖励与冷却已经结算，只补做剩余物品清理和界面关闭。
            handleExternalClose();
            closeInventory();
            return;
        }
        ended = true;
        cancelTaskSafely();
        closeDisplaySafely(false);

        boolean anyRevealed = revealed > 0;
        if (!anyRevealed) {
            // 还没搜到任何东西，退还花费，不进入冷却
            refundCostSafely();
        } else {
            // 中途取消只保留已经翻出来的物品，不发放金钱/经验/命令奖励。
            // 额外奖励必须在 finishSearch() 完整搜完后才结算。
            markLootedSafely();
            settleRemainingItemsSafely();
        }

        try {
            Compat.playSound(player, settings.sound("cancel"), 1.0F, 0.8F);
        } catch (Throwable exception) {
            plugin.getLogger().warning("播放取消音效失败: " + exception.getMessage());
        }
        try {
            if (messagePath != null && player.isOnline()) {
                messages.send(player, messagePath);
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("发送取消提示失败: " + exception.getMessage());
        } finally {
            // 无论提示/音效/存储是否异常，都必须关闭界面并释放会话与点位锁。
            try {
                closeInventory();
            } catch (Throwable exception) {
                plugin.getLogger().warning("关闭搜刮界面失败: " + exception.getMessage());
                plugin.getSearchManager().removeSession(player, this);
            }
        }
    }

    /** 玩家主动关闭界面 / 被其它界面顶掉 */
    public void handleExternalClose() {
        if (ended) {
            return;
        }
        if (settings.debug) {
            String top = "null";
            boolean same = false;
            try {
                Inventory open = player.getOpenInventory().getTopInventory();
                top = String.valueOf(open);
                same = open == inventory;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSession.java:518", t);
                // 玩家可能已离线，调试日志不能反过来制造异常
            }
            plugin.getLogger().info("[调试] 搜刮界面被替换: 当前=" + top + " 期望=" + inventory
                    + " 相等=" + same);
        }
        if (finished) {
            ended = true;
            cancelTaskSafely();
            closeDisplaySafely(false);
            try {
                settleRemainingItemsSafely();
            } finally {
                try {
                    plugin.getSearchManager().removeSession(player, this);
                } finally {
                    // 第三方插件可能还持有旧 Inventory/SearchHolder；主动断开物品与界面引用，
                    // 避免已结束会话被外部引用时继续吊住整箱 ItemStack。
                    releaseSessionReferences();
                }
            }
            return;
        }
        cancel("search.cancelled");
    }





    @Override
    protected SearchSession self() {
        return this;
    }

    @Override
    protected void closeInventory() {
        closing = true;
        // 只关闭「属于自己的」界面：旧会话延迟关闭时可能已经把
        // 玩家新开的搜刮界面关掉，必须先确认当前界面还是本会话的
        if (isViewing()) {
            try {
                player.closeInventory();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSession.java:561", t);
                // 忽略
            }
        }
        endQuietly();
    }




    // ============================================================
    //  界面事件
    // ============================================================

    /** 处理点击；保留单参数入口，供外部 API/旧调用方使用。 */
    public void handleClick(InventoryClickEvent event) {
        handleClick(event, event.getView().getTopInventory().getHolder());
    }

    /**
     * 处理点击，复用 {@link SearchManager} 已经取到的顶层 Holder。
     * <p>
     * 点击是搜刮界面最频繁的事件；SearchManager 为了路由已经读过一次
     * {@code getTopInventory()}，这里不再重复创建视图包装对象。传入的 Holder
     * 仍然会逐次校验会话身份，不能因为复用而放松安全边界。
     */
    public void handleClick(InventoryClickEvent event, InventoryHolder topHolder) {
        // 任何属于搜刮界面的点击先取消，避免旧会话/已结束会话的界面被用来倒腾物品。
        event.setCancelled(true);
        // 1.8 下视图里的顶层背包是包装对象，不能用 == 比较；
        // 直接用事件自带的顶层 Holder 验证归属，避免每次点击再构造一次 getOpenInventory 视图。
        // 已结束/正在关闭的会话绝不能再响应点击（重载时全局线程可能先把会话标记为结束）。
        if (inventory == null || ended || closing || player == null || !player.isOnline()) {
            return;
        }
        int rawSlot = event.getRawSlot();
        // 点击玩家自己的背包先快速返回：常见点击不需要再验证顶层 Holder。
        // 事件已经在方法开头取消，返回只表示不处理，不会放开物品移动。
        if (rawSlot < 0 || rawSlot >= topInventorySize) {
            return;
        }
        if (!(topHolder instanceof SearchHolder)
                || ((SearchHolder) topHolder).getSession() != this) {
            return;
        }
        if (settings.debug) {
            plugin.getLogger().info("[调试] 点击格: raw=" + rawSlot
                    + " flag=" + (rawSlot >= 0 && rawSlot < collectableFlags.length && collectableFlags[rawSlot])
                    + " holder=true, ended=" + ended + " closing=" + closing
                    + " 已取=" + collectableCount + " 剩余=" + remainingItems);
        }

        // 已经翻出来的战利品：无论搜索是否结束，点了就能直接拿走
        if (rawSlot < collectableFlags.length && collectableFlags[rawSlot]) {
            collectSlot(rawSlot);
            return;
        }

        // 未翻出来的格子保持锁定：仿 PhatLoots-Advanced，只能等待品质节奏逐格刷新，
        // 玩家不能点击跳过搜索时间。
    }

    /** 把某个格子里的战利品收入背包 */
    private void collectSlot(int rawSlot) {
        if (settings.debug) {
            plugin.getLogger().info("[调试] 尝试取走: raw=" + rawSlot + " 剩余=" + remainingItems);
        }
        ItemStack item;
        try {
            item = inventory.getItem(rawSlot);
        } catch (Throwable exception) {
            item = collectableItems[rawSlot];
            plugin.getLogger().warning("读取搜刮格物品失败，尝试使用揭晓备份: " + exception.getMessage());
        }
        if (ItemUtil.isAir(item)) {
            // 界面可能被其它插件提前清空；优先用揭晓时保留的引用，
            // 否则玩家会看到“格子里有东西，点一下却什么都没拿到”。
            item = collectableItems[rawSlot];
            if (!ItemUtil.isAir(item)) {
                collectableItems[rawSlot] = null;
                giveItem(item);
            }
            // 物品确实不存在时同步清标记，避免计数永久残留；
            // remainingItems 也必须减掉，否则玩家永远等不到“全部拿完”的自动关闭。
            collectableFlags[rawSlot] = false;
            collectableItems[rawSlot] = null;
            // 格子已经空了（物品已从备份发放或确认不存在），不再算作战利品格；
            // 完成清理时清空该格，避免留下“搜索中”的静态占位。
            lootSlotFlags[rawSlot] = false;
            if (collectableCount > 0) {
                collectableCount--;
            }
            if (remainingItems > 0) {
                remainingItems--;
            }
            scheduleCloseAfterCollection();
            return;
        }
        try {
            inventory.setItem(rawSlot, null);
        } catch (Throwable exception) {
            // 界面写入失败时不要清标记，否则物品还在格子里、计数却已经减少。
            plugin.getLogger().warning("移除搜刮格物品失败: " + exception.getMessage());
            return;
        }
        collectableFlags[rawSlot] = false;
        collectableItems[rawSlot] = null;
        // 物品已经取走，格位不再需要保留“战利品已放置”标记；若还有物品未揭示，
        // 完成清理时这个空格会被清空，而不会留下一个空槽。
        lootSlotFlags[rawSlot] = false;
        if (collectableCount > 0) {
            collectableCount--;
        }
        giveItem(item);
        if (remainingItems > 0) {
            remainingItems--;
        }
        // 先安排收尾再播放音效：音效名写错/客户端断开时 playSound 可能抛异常，
        // 不能因此让“最后一件取完”的自动关闭永远不执行。
        scheduleCloseAfterCollection();
        try {
            Compat.playSound(player, revealSound, 1.0F, 1.4F);
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("播放拾取音效失败: " + exception.getMessage());
            }
        }
    }

    /** 已揭示且已取完时，稍等 15 tick 自动关闭；避免玩家反复手动关界面。 */
    private void scheduleCloseAfterCollection() {
        // 只有“全部揭示完成”后才能因为拿空当前格子而关闭。
        // 手动翻找时玩家可能先收走已揭示的物品，但后面还有未揭示的奖励，
        // 此时关闭会把尚未翻出的战利品白白吞掉。
        if (remainingItems > 0 || (!finished && revealed < totalItems)) {
            return;
        }
        scheduleClose(15L);
    }

    /** 处理关闭事件 */
    public void handleClose(InventoryCloseEvent event) {
        if (settings.debug) {
            plugin.getLogger().info("[调试] 关闭事件: closing=" + closing + " ended=" + ended
                    + " finished=" + finished + " 视图=" + event.getView().getTopInventory());
        }
        if (closing || ended) {
            return;
        }
        handleExternalClose();
    }

    /** 玩家受伤 */
    public void onDamage() {
        if (!finished && !ended) {
            cancel("search.cancelled-damage");
        }
    }

    // ============================================================
    //  Getter
    // ============================================================

    public Player getPlayer() {
        return player;
    }

    public SearchPoint getPoint() {
        return point;
    }

    public LootTable getTable() {
        return table;
    }

    public boolean isFinished() {
        return finished;
    }

    public boolean isEnded() {
        return ended;
    }
}
