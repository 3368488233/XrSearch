package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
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
abstract class SessionState {
    protected XrSearchContext plugin;
    protected Player player;
    protected SearchPoint point;
    protected LootTable table;
    protected SettingsSnapshot settings;
    protected Messages messages;
    /**
     * 进度物品构造器与格内进度开关在会话生命周期内不会变化：
     * 配置重载会结束旧会话并新建对象，所以这里直接捕获，热路径不再逐 tick
     * 通过插件 getter/配置字段重复取值。
     */
    protected SlotProgress slotProgress;
    protected boolean slotProgressEnabled;
    /** 跨服冷却占位凭据：仅 SQL 模式、非 bypass 时非空。 */
    protected String reservationId;
    protected java.util.UUID reservationOwner;
    protected String reservationKey;
    /** 占位凭据是否已随领奖记录持久化提交；未提交时结束会话必须归还占位。 */
    protected boolean reservationSubmitted;

    /** P0-03 领奖 WAL 凭据：operationId 在扣费前生成，PAID 后进入会话，奖励可见前必须落 AWARDED。 */
    protected String claimOperationId;
    protected java.util.UUID claimOwner;
    protected String claimPointKey;
    protected volatile boolean claimAwardedMarked;
    protected volatile boolean claimCommitted;
    protected volatile boolean claimAwardPending;
    protected volatile boolean claimAwardFailed;
    protected volatile boolean claimRecoveryDeferred;
    protected volatile boolean claimRollbackRequested;
    protected volatile boolean claimRefundUnconfirmed;
    protected AtomicBoolean claimAwardGuard = new AtomicBoolean(false);

    String getClaimOperationId() {
        return claimOperationId;
    }

    protected void assignClaim(String operationId, java.util.UUID owner, String pointKey) {
        this.claimOperationId = operationId;
        this.claimOwner = owner;
        this.claimPointKey = pointKey;
    }

    /** 会话成功打开后接收开箱前的跨服占位，领奖提交成功前不得释放。 */
    protected void assignReservation(String reservationId, java.util.UUID reservationOwner, String reservationKey) {
        this.reservationId = reservationId;
        this.reservationOwner = reservationOwner;
        this.reservationKey = reservationKey;
        this.reservationSubmitted = false;
    }

    /** 结束会话时若占位从未随领奖提交，则立即释放，避免其他子服被无谓阻塞到 TTL。 */
    protected void releaseUnusedReservation() {
        if (reservationSubmitted || reservationId == null
                || reservationOwner == null || reservationKey == null) {
            return;
        }
        String id = reservationId;
        java.util.UUID owner = reservationOwner;
        String key = reservationKey;
        reservationId = null;
        reservationOwner = null;
        reservationKey = null;
        try {
            plugin.getStorage().releaseReservationAsync(owner, key, id);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SessionState.java:104", t);
            // 释放失败时依赖 TTL 过期兜底
        }
    }

    /**
     * 待揭示物品与品质按原顺序保存，用只前进的下标消费。
     * 最多 45 件，直接用定长数组，避免 ArrayList 的扩容判断与下标边界检查；
     * 数组长度统一引用 {@link RollResult#MAX_ITEMS}，与抽取层和 45 格界面上限保持一致。
     */
    protected ItemStack[] waitingItems = new ItemStack[RollResult.MAX_ITEMS];
    protected String[] waitingQualities = new String[RollResult.MAX_ITEMS];
    protected int waitingCount = 0;
    protected int waitingIndex = 0;
    /** 本次会话按揭示顺序排列的格位；最多 45 个，直接用原始数组避免 Integer 装箱。 */
    protected int[] lootSlots = new int[RollResult.MAX_ITEMS];
    protected int lootSlotCountUsed = 0;
    /** 45 个战利品格位是否已揭示，替代 HashSet<Integer>，避免每次点击/揭示装箱 */
    protected boolean[] revealedFlags = new boolean[RollResult.MAX_ITEMS];
    /** 45 个格位是否还有已揭示、待玩家取走的战利品；布尔数组避免 HashSet 装箱与迭代器分配 */
    protected boolean[] collectableFlags = new boolean[RollResult.MAX_ITEMS];
    /**
     * 手动模式下每个格位对应物品的兜底引用。界面关闭/被其它插件清空时，
     * 某些服务端会让 Inventory#getItem 提前返回空气；保留引用可以避免战利品凭空消失。
     */
    protected ItemStack[] collectableItems = new ItemStack[RollResult.MAX_ITEMS];
    protected int collectableCount = 0;
    /** 45 个战利品格位标记，结束清理时避免 O(45×45) 的 contains 扫描 */
    protected boolean[] lootSlotFlags = new boolean[RollResult.MAX_ITEMS];
    /**
     * 是否还有“占位可能留在格子里、但没有成功展示战利品”的格位。
     * 正常完成时所有实际格位都有战利品，这个标志保持 false，完成态可以完全跳过
     * 45 格扫描和 setItem(null)；只有写入失败/空队列项才置 true。
     */
    protected boolean lootSlotNeedsCleanup = false;
    /** 自动揭示游标：只向前走，保证 nextFreeLootSlot() 整体 O(45)，而不是每次从头扫描 */
    protected int lootCursor = 0;
    protected Inventory inventory;
    /** 顶层容器格子数；界面只在 open() 创建一次，点击路径不再反复调用 Inventory#getSize。 */
    protected int topInventorySize;
    protected ProgressDisplay display;

    protected int totalItems;
    /** 本次界面使用的战利品格数量，同时也是箱子界面大小：<=27 用三行 27 格，>27 用五行 45 格。 */
    protected int lootSlotCount;
    /** 27/45 格界面的行数；构造时算一次，避免排序比较器与逐列换算反复做除法。 */
    protected int slotRows;
    /** 每件战利品揭晓前需要等待的毫秒数（品质驱动）；原生长度最多 45，用数组避免 Long 装箱。 */
    protected long[] revealDelays = new long[RollResult.MAX_ITEMS];
    protected int revealDelayCount = 0;
    protected long totalDurationMillis;
    protected double speedMultiplier;
    protected boolean autoCollect;
    protected double cost;
    /** 开箱后第三方事件仍可能持有 RollResult；奖励快照避免会话结算时被异步改写。 */
    protected double rewardMoney;
    protected int rewardExp;
    protected List<String> rewardCommands = new ArrayList<String>();
    protected List<String> rewardMessages = new ArrayList<String>();
    protected Location startLocation;
    /** 允许离开的最大距离平方；构造时算一次，逐 tick 比较不再做乘法。 */
    protected double cancelMoveDistanceSquared;
    /** 当前世界缓存，避免每 tick 调 player.getWorld() */
    protected World startWorld;
    /** 可复用的位置对象：每 tick 不再 new Location，也不做 sqrt */
    protected Location checkLocation;
    /** 粒子位置只解析一次，避免每件战利品都 Bukkit.getWorld 或 clone */
    protected Location effectLocation;
    protected Location revealParticleLocation;
    protected Location finishParticleLocation;
    protected int ticks = 0;
    /**
     * 界面真正打开后的纳秒基准；不能用构造时时间，否则构造、抽奖、打开界面的耗时
     * 会被算进第一件战利品，玩家可能一打开就看到高于 1% 的数字，甚至首件提前揭晓。
     */
    protected long startNanos;
    protected long elapsedMillis = 0L;
    protected long nextRevealAt = Long.MAX_VALUE;
    /**
     * 当前这一件战利品的独立计时起点与时长。显式保存后，进度只依赖这两个值，
     * 不再用 nextRevealAt 反推起点，避免服务器卡顿或重排时把进度算偏。
     */
    protected long currentItemStartMillis;
    protected long currentItemDurationMillis;
    /**
     * 已揭示件数。只在会话所属的区域线程（tick/GUI 点击）读写，跨线程没有任何读者，
     * 因此不用 volatile：既省掉每次揭示的 volatile 写屏障，也避免 volatile++ 非原子语义的误用。
     */
    protected int revealed = 0;
    protected int remainingItems = 0;
    /** 以下状态可能由区域线程与 /xrs reload 的全局线程同时读写，必须保证可见性 */
    protected volatile boolean finished = false;
    protected volatile boolean closing = false;
    protected volatile boolean ended = false;
    protected int lastDisplayedRevealed = -1;
    /** 整体进度上一次显示到的整数百分比；避免每 tick 重写进度条，同时让底部进度不再等到揭晓才跳。 */
    protected int lastDisplayedProgressPercent = -1;
    /** 当前正在搜索的格位；只在这一个格子里显示进度数字。 */
    protected int lastProgressSlot = -1;
    /** 当前格上次显示的整数百分比，避免每 tick 重写同一个物品。 */
    protected int lastSlotProgressPercent = -1;
    /**
     * 下一次可能产生新整数百分比的时间点。
     * 百分比只在跨过 1% 边界时变化；边界之间不必每 tick 做一次乘除和钳制。
     * 只在当前格、当前件未变化且时间未到边界时跳过，揭示/重排会重新校准。
     */
    protected long nextSlotProgressAtMillis = 0L;
    /** 上次刷新格内进度时的已揭示件数；揭示后必须强制刷新一格，防止百分比恰好相同而漏画新的目标格。 */
    protected int lastSlotProgressRevealed = -1;
    /** 会话期间不会变的三条音效名，构造时取一次，省掉每 20 tick 的配置查找。 */
    protected String tickSound;
    protected String revealSound;
    protected String finishSound;
    /** 所有未揭示格共用的静态“搜索中”占位，不写百分比。 */
    protected ItemStack staticUnknownItem;
    /** 防止重复安排自动关闭；关闭任务可能由点击、完成、外部清理多路触发。 */
    protected volatile boolean closeScheduled = false;
    protected volatile Scheduler.TaskHandle task;
    /** 延迟关闭任务；玩家提前关界面时主动取消，避免终态会话留下无意义任务。 */
    protected volatile Scheduler.TaskHandle closeTask;
    /** 退款/冷却/剩余物品结算/额外奖励各只允许执行一次，防止取消与重载并发时重复退款或重复发放 */
    protected AtomicBoolean refundDone = new AtomicBoolean(false);
    protected AtomicBoolean cooldownDone = new AtomicBoolean(false);
    protected AtomicBoolean leftoverDone = new AtomicBoolean(false);
    protected AtomicBoolean awardDone = new AtomicBoolean(false);
}
