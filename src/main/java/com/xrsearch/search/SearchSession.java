package com.xrsearch.search;

import com.xrsearch.XrSearch;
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
public class SearchSession {

    private final XrSearch plugin;
    private final Player player;
    private final SearchPoint point;
    private final LootTable table;
    private final SettingsSnapshot settings;
    private final Messages messages;
    /**
     * 进度物品构造器与格内进度开关在会话生命周期内不会变化：
     * 配置重载会结束旧会话并新建对象，所以这里直接捕获，热路径不再逐 tick
     * 通过插件 getter/配置字段重复取值。
     */
    private final SlotProgress slotProgress;
    private final boolean slotProgressEnabled;

    /**
     * 待揭示物品与品质按原顺序保存，用只前进的下标消费。
     * 最多 45 件，直接用定长数组，避免 ArrayList 的扩容判断与下标边界检查；
     * 数组长度统一引用 {@link RollResult#MAX_ITEMS}，与抽取层和 45 格界面上限保持一致。
     */
    private final ItemStack[] waitingItems = new ItemStack[RollResult.MAX_ITEMS];
    private final String[] waitingQualities = new String[RollResult.MAX_ITEMS];
    private int waitingCount = 0;
    private int waitingIndex = 0;
    /** 本次会话按揭示顺序排列的格位；最多 45 个，直接用原始数组避免 Integer 装箱。 */
    private final int[] lootSlots = new int[RollResult.MAX_ITEMS];
    private int lootSlotCountUsed = 0;
    /** 45 个战利品格位是否已揭示，替代 HashSet<Integer>，避免每次点击/揭示装箱 */
    private final boolean[] revealedFlags = new boolean[RollResult.MAX_ITEMS];
    /** 45 个格位是否还有已揭示、待玩家取走的战利品；布尔数组避免 HashSet 装箱与迭代器分配 */
    private final boolean[] collectableFlags = new boolean[RollResult.MAX_ITEMS];
    /**
     * 手动模式下每个格位对应物品的兜底引用。界面关闭/被其它插件清空时，
     * 某些服务端会让 Inventory#getItem 提前返回空气；保留引用可以避免战利品凭空消失。
     */
    private final ItemStack[] collectableItems = new ItemStack[RollResult.MAX_ITEMS];
    private int collectableCount = 0;
    /** 45 个战利品格位标记，结束清理时避免 O(45×45) 的 contains 扫描 */
    private final boolean[] lootSlotFlags = new boolean[RollResult.MAX_ITEMS];
    /**
     * 是否还有“占位可能留在格子里、但没有成功展示战利品”的格位。
     * 正常完成时所有实际格位都有战利品，这个标志保持 false，完成态可以完全跳过
     * 45 格扫描和 setItem(null)；只有写入失败/空队列项才置 true。
     */
    private boolean lootSlotNeedsCleanup = false;
    /** 自动揭示游标：只向前走，保证 nextFreeLootSlot() 整体 O(45)，而不是每次从头扫描 */
    private int lootCursor = 0;
    private Inventory inventory;
    /** 顶层容器格子数；界面只在 open() 创建一次，点击路径不再反复调用 Inventory#getSize。 */
    private int topInventorySize;
    private ProgressDisplay display;

    private final int totalItems;
    /** 本次界面使用的战利品格数量，同时也是箱子界面大小：<=27 用三行 27 格，>27 用五行 45 格。 */
    private final int lootSlotCount;
    /** 27/45 格界面的行数；构造时算一次，避免排序比较器与逐列换算反复做除法。 */
    private final int slotRows;
    /** 每件战利品揭晓前需要等待的毫秒数（品质驱动）；原生长度最多 45，用数组避免 Long 装箱。 */
    private final long[] revealDelays = new long[RollResult.MAX_ITEMS];
    private int revealDelayCount = 0;
    private final long totalDurationMillis;
    private final double speedMultiplier;
    private final boolean autoCollect;
    private final double cost;
    /** 开箱后第三方事件仍可能持有 RollResult；奖励快照避免会话结算时被异步改写。 */
    private final double rewardMoney;
    private final int rewardExp;
    private final List<String> rewardCommands = new ArrayList<String>();
    private final List<String> rewardMessages = new ArrayList<String>();
    private final Location startLocation;
    /** 允许离开的最大距离平方；构造时算一次，逐 tick 比较不再做乘法。 */
    private final double cancelMoveDistanceSquared;
    /** 当前世界缓存，避免每 tick 调 player.getWorld() */
    private final World startWorld;
    /** 可复用的位置对象：每 tick 不再 new Location，也不做 sqrt */
    private final Location checkLocation;
    /** 粒子位置只解析一次，避免每件战利品都 Bukkit.getWorld 或 clone */
    private final Location effectLocation;
    private final Location revealParticleLocation;
    private final Location finishParticleLocation;
    private int ticks = 0;
    /**
     * 界面真正打开后的纳秒基准；不能用构造时时间，否则构造、抽奖、打开界面的耗时
     * 会被算进第一件战利品，玩家可能一打开就看到高于 1% 的数字，甚至首件提前揭晓。
     */
    private long startNanos;
    private long elapsedMillis = 0L;
    private long nextRevealAt = Long.MAX_VALUE;
    /**
     * 当前这一件战利品的独立计时起点与时长。显式保存后，进度只依赖这两个值，
     * 不再用 nextRevealAt 反推起点，避免服务器卡顿或重排时把进度算偏。
     */
    private long currentItemStartMillis;
    private long currentItemDurationMillis;
    /**
     * 已揭示件数。只在会话所属的区域线程（tick/GUI 点击）读写，跨线程没有任何读者，
     * 因此不用 volatile：既省掉每次揭示的 volatile 写屏障，也避免 volatile++ 非原子语义的误用。
     */
    private int revealed = 0;
    private int remainingItems = 0;
    /** 以下状态可能由区域线程与 /xrs reload 的全局线程同时读写，必须保证可见性 */
    private volatile boolean finished = false;
    private volatile boolean closing = false;
    private volatile boolean ended = false;
    private int lastDisplayedRevealed = -1;
    /** 整体进度上一次显示到的整数百分比；避免每 tick 重写进度条，同时让底部进度不再等到揭晓才跳。 */
    private int lastDisplayedProgressPercent = -1;
    /** 当前正在搜索的格位；只在这一个格子里显示进度数字。 */
    private int lastProgressSlot = -1;
    /** 当前格上次显示的整数百分比，避免每 tick 重写同一个物品。 */
    private int lastSlotProgressPercent = -1;
    /**
     * 下一次可能产生新整数百分比的时间点。
     * 百分比只在跨过 1% 边界时变化；边界之间不必每 tick 做一次乘除和钳制。
     * 只在当前格、当前件未变化且时间未到边界时跳过，揭示/重排会重新校准。
     */
    private long nextSlotProgressAtMillis = 0L;
    /** 上次刷新格内进度时的已揭示件数；揭示后必须强制刷新一格，防止百分比恰好相同而漏画新的目标格。 */
    private int lastSlotProgressRevealed = -1;
    /** 会话期间不会变的三条音效名，构造时取一次，省掉每 20 tick 的配置查找。 */
    private final String tickSound;
    private final String revealSound;
    private final String finishSound;
    /** 所有未揭示格共用的静态“搜索中”占位，不写百分比。 */
    private ItemStack staticUnknownItem;
    /** 防止重复安排自动关闭；关闭任务可能由点击、完成、外部清理多路触发。 */
    private volatile boolean closeScheduled = false;
    private volatile Scheduler.TaskHandle task;
    /** 延迟关闭任务；玩家提前关界面时主动取消，避免终态会话留下无意义任务。 */
    private volatile Scheduler.TaskHandle closeTask;
    /** 退款/冷却/剩余物品结算/额外奖励各只允许执行一次，防止取消与重载并发时重复退款或重复发放 */
    private final AtomicBoolean refundDone = new AtomicBoolean(false);
    private final AtomicBoolean cooldownDone = new AtomicBoolean(false);
    private final AtomicBoolean leftoverDone = new AtomicBoolean(false);
    private final AtomicBoolean awardDone = new AtomicBoolean(false);

    public SearchSession(XrSearch plugin, Player player, SearchPoint point, LootTable table,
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
            ItemStack copy = com.xrsearch.util.ItemUtil.copy(item);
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
        // 直接在原始数组上抽格、排序，避免每次开箱创建 ArrayList<Integer>
        // 和大量 Integer 装箱；45 格虽小，但开箱是玩家高频操作。
        if ("SEQUENTIAL".equalsIgnoreCase(settings.slotPlacement)) {
            for (int i = 0; i < count; i++) {
                lootSlots[i] = slotForIndex(i);
            }
        } else {
            for (int i = 0; i < lootSlotCount; i++) {
                lootSlots[i] = i;
            }
            // current() 本身很轻，但一次开箱最多要抽 45 次；只取一次线程局部引用，
            // 避免在循环里反复走 ThreadLocal 查找。
            java.util.concurrent.ThreadLocalRandom random =
                    java.util.concurrent.ThreadLocalRandom.current();
            for (int i = 0; i < count; i++) {
                int swap = i + random.nextInt(lootSlotCount - i);
                int value = lootSlots[i];
                lootSlots[i] = lootSlots[swap];
                lootSlots[swap] = value;
            }
        }
        if ("RANDOM".equalsIgnoreCase(settings.revealOrder)) {
            // 只打乱前 count 个已抽中的格位，Fisher-Yates 不需要额外集合。
            java.util.concurrent.ThreadLocalRandom random =
                    java.util.concurrent.ThreadLocalRandom.current();
            for (int i = count - 1; i > 0; i--) {
                int swap = random.nextInt(i + 1);
                int value = lootSlots[i];
                lootSlots[i] = lootSlots[swap];
                lootSlots[swap] = value;
            }
        } else if ("TOP_TO_BOTTOM".equalsIgnoreCase(settings.revealOrder)) {
            // 最多 45 个，插入排序的常数和缓存局部性都优于装箱排序。
            for (int i = 1; i < count; i++) {
                int value = lootSlots[i];
                int rank = revealRank(value);
                int j = i - 1;
                while (j >= 0 && revealRank(lootSlots[j]) > rank) {
                    lootSlots[j + 1] = lootSlots[j];
                    j--;
                }
                lootSlots[j + 1] = value;
            }
        } else {
            Arrays.sort(lootSlots, 0, count);
        }
        lootSlotCountUsed = count;
        for (int i = 0; i < count; i++) {
            lootSlotFlags[lootSlots[i]] = true;
        }
    }

    /** 逐列揭示时的格位序号：0,9,18,...,1,10,19,... */
    private int revealRank(int slot) {
        return (slot % 9) * slotRows + (slot / 9);
    }

    /**
     * 顺序摆放时的第 index 个战利品格位。
     * TOP_TO_BOTTOM 是“逐列”：0,9,18,27,36,1,10...；其它值按行优先。
     */
    private int slotForIndex(int index) {
        if ("TOP_TO_BOTTOM".equalsIgnoreCase(settings.revealOrder)) {
            // 逐列：0,9,18,1,10,19...；先算余数再乘列宽，括号写清楚避免读错优先级。
            return ((index % slotRows) * 9) + (index / slotRows);
        }
        return index;
    }

    /**
     * 未搜索格子的图标。
     * <p>
     * percent 只应传给“当前正在搜索的那一格”：该格使用染色玻璃块/玻璃板 + 堆叠数量显示百分比；
     * 其他未揭示格使用 percent=0 的静态占位，不显示数字。材质不可用时自动回退到
     * 原来的静态占位，不影响搜刮逻辑。
     * <p>
     * 契约：该方法不返回 null。构造失败会抛异常，由调用方按“本次刷新失败”处理，
     * 下一 tick 继续重试，不会把空格子写进界面。
     */
    private ItemStack buildUnknownItem(int percent) {
        if (percent > 0 && slotProgressEnabled) {
            ItemStack progressItem = slotProgress == null
                    ? null : slotProgress.createForDisplay(player, settings, percent);
            if (progressItem != null) {
                return progressItem;
            }
        }
        List<String> lore = new ArrayList<String>();
        if (percent > 0) {
            lore.add("&7搜索进度 &f" + percent + "%");
        }
        lore.add("&7正在搜索战利品...");
        String configuredMaterial = settings.searchingMaterial;
        String resolvedMaterial = ProgressColor.isKnown(configuredMaterial)
                ? ProgressColor.glassMaterial(configuredMaterial, settings.placeholderShape)
                : configuredMaterial;
        Material material = MaterialCompat.firstOf(resolvedMaterial,
                "LIGHT_GRAY_STAINED_GLASS_PANE", "WHITE_STAINED_GLASS_PANE", "WHITE_STAINED_GLASS",
                "GRAY_STAINED_GLASS", "STAINED_GLASS_PANE", "PAPER");
        String name = settings.searchingName == null ? "&f搜索中" : settings.searchingName;
        if (name.contains("%progress%")) {
            name = name.replace("%progress%", percent > 0 ? percent + "%" : "").trim();
        } else if (percent > 0) {
            name = name + " &7" + percent + "%";
        }
        ItemStack item = ItemUtil.guiItem(material, name, lore);
        ItemUtil.applyLegacyData(item, resolvedMaterial);
        // 正常路径由 SlotProgress 构造带数量的进度物品；只有玻璃/ItemMeta
        // 不可用时才会走到这里。兜底占位也必须把百分比写进堆叠数量，否则
        // 旧服务端或第三方物品实现会让“格内进度数字”彻底消失。
        if (percent > 0) {
            int amount = Math.max(1, Math.min(99, percent));
            try {
                item.setAmount(amount);
            } catch (Throwable ignored) {
                try {
                    item.setAmount(Math.min(amount, 64));
                } catch (Throwable ignoredAgain) {
                    // 连数量都不支持时保留名称/Lore 中的百分比，至少不丢功能。
                }
            }
        }
        if (settings.searchingModelData > 0) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                Compat.setCustomModelData(meta, settings.searchingModelData);
                item.setItemMeta(meta);
            }
        }
        return item;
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

    /**
     * 当前正在搜索的那一件战利品的独立百分比。
     * <p>
     * 与全局 BossBar 不同：这里按“当前这一件的搜索时长”从 1% 走到 99%，
     * 100% 时下一 tick 用战利品替换该格。其他未揭示格不显示数字。
     */
    private int currentItemProgressPercent() {
        // 调用方 refreshSlotProgress() 已经先判断 slotProgressEnabled；
        // 这里不再重复读字段，保持热路径只做一次开关判断。
        if (totalItems <= 0 || revealed >= totalItems
                || revealDelayCount == 0 || currentItemDurationMillis <= 0L) {
            return 0;
        }
        long elapsedInItem = Math.max(0L, elapsedMillis - currentItemStartMillis);
        long percent = elapsedInItem * 100L / currentItemDurationMillis;
        return (int) Math.max(1L, Math.min(99L, percent));
    }

    /**
     * 底部整体进度：按整场真实耗时计算，而不是只按已揭晓件数跳变。
     * 未完成时最高显示 99%；完成由 finishSearch() 的 closeDisplaySafely(true) 刷到 100%。
     */
    private int overallProgressPercent() {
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
     * 只在当前正在搜索的格位上显示进度；其他未揭示格保持静态占位。
     * 旧格位在换目标时恢复静态外观（已经揭示的格位由战利品覆盖，不需要恢复）。
     */
    private boolean updateSlotProgress(int activeSlot, int percent) {
        if (inventory == null || finished || percent <= 0
                || activeSlot < 0 || activeSlot >= lootSlotCount || revealedFlags[activeSlot]) {
            return false;
        }
        ItemStack placeholder;
        try {
            placeholder = buildUnknownItem(percent);
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("构造格内进度占位失败: " + exception.getMessage());
            }
            return false;
        }
        try {
            if (lastProgressSlot >= 0 && lastProgressSlot != activeSlot
                    && !revealedFlags[lastProgressSlot]) {
                inventory.setItem(lastProgressSlot, staticUnknownItem);
            }
            inventory.setItem(activeSlot, placeholder);
            return true;
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("刷新格内进度失败: " + exception.getMessage());
            }
            return false;
        }
    }

    /** 计算当前活动格位与独立进度，并只在该格变化时重写物品栏。 */
    private void refreshSlotProgress() {
        if (!slotProgressEnabled || inventory == null || finished) {
            return;
        }
        // 活动格只在“揭示下一件”时前移；揭示数量没变时直接用上次的格位，
        // 省掉每 tick 的 nextFreeLootSlot 扫描，只比一次时间换算出的百分比。
        if (revealed == lastSlotProgressRevealed && lastProgressSlot >= 0) {
            // 百分比是整数，跨过 1% 边界之前结果必然相同；边界之间直接返回，
            // 把每 tick 的乘除/钳制降到约每 1% 一次。揭示、重排会重新校准时间点。
            if (elapsedMillis < nextSlotProgressAtMillis) {
                return;
            }
            int percent = currentItemProgressPercent();
            if (percent == lastSlotProgressPercent) {
                armNextSlotProgress(percent);
                return;
            }
            if (updateSlotProgress(lastProgressSlot, percent)) {
                lastSlotProgressPercent = percent;
                armNextSlotProgress(percent);
            }
            return;
        }
        int activeSlot = nextFreeLootSlot();
        int percent = currentItemProgressPercent();
        // 写入成功后才记录状态；临时写失败时下一 tick 仍会重试，不能把数字永久冻结。
        if (updateSlotProgress(activeSlot, percent)) {
            lastProgressSlot = activeSlot;
            lastSlotProgressPercent = percent;
            lastSlotProgressRevealed = revealed;
            armNextSlotProgress(percent);
        }
    }

    /**
     * 计算下一次可能跨过整数百分比的时间点。
     * 百分比公式为 floor(elapsed * 100 / duration) 后再钳制到 1–99，
     * 因此下一次变化发生在 elapsed >= ceil((percent + 1) * duration / 100)。
     * duration 由配置限制在 24 小时内，乘 100 不会溢出 long。
     */
    private void armNextSlotProgress(int percent) {
        if (percent <= 0 || percent >= 99 || currentItemDurationMillis <= 0L) {
            nextSlotProgressAtMillis = Long.MAX_VALUE;
            return;
        }
        long nextPercent = percent + 1L;
        long offset = (nextPercent * currentItemDurationMillis + 99L) / 100L;
        long target = currentItemStartMillis + offset;
        // 极端时钟/配置异常时宁可下一 tick 重新计算，也不要永久跳过刷新。
        nextSlotProgressAtMillis = target > currentItemStartMillis ? target : 0L;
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
            if (exception instanceof ThreadDeath) {
                throw (ThreadDeath) exception;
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

    private void updateDisplay(double progress) {
        if (display == null) {
            return;
        }
        String text = messages.get("search.progress",
                "bar", display.barText(progress),
                "progress", String.valueOf(Text.percent(progress)));
        display.update(progress, text);
    }

    // ============================================================
    //  揭示
    // ============================================================

    /** 揭示下一件 */
    private void revealNext() {
        if (waitingIndex >= waitingCount) {
            return;
        }
        int slot = nextFreeLootSlot();
        if (slot < 0) {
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
            } catch (Throwable ignored) {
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

    /**
     * 自动揭示时按 lootSlots 的排列顺序取“下一个还没揭示的格位”。
     * lootSlots 已经按 reveal-order 排好；不能直接用 lootSlots[revealed]：
     * 已揭示数量与格位下标不是一回事，重载/并发清理后可能跳格。
     * 游标只前进不回退：每个槽位最多被跳过一次，整体 O(45) 而不是每次 O(45²)。
     */
    private int nextFreeLootSlot() {
        while (lootCursor < lootSlotCountUsed) {
            int slot = lootSlots[lootCursor];
            if (revealedFlags[slot]) {
                lootCursor++;
                continue;
            }
            return slot;
        }
        return -1;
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

    /**
     * 自动入包后的展示副本：保留原物品图标、名称和附魔，只追加一行“已收入背包”。
     * 这里必须 clone，绝不能改 waitingItems 里的原物品，否则后续统计/日志会带上展示 lore。
     * <p>
     * 展示层异常不能中断发放：clone/ItemMeta 在第三方自定义物品上可能抛错，
     * 此时退化为一个独立的安全副本，绝不能让已经 revealed++ 的物品凭空消失。
     */
    private ItemStack collectedDisplay(ItemStack item) {
        if (item == null) {
            return null;
        }
        ItemStack display;
        try {
            display = item.clone();
        } catch (Throwable ignored) {
            // 少数第三方 ItemStack 实现的 clone 会失败；用最基础的构造器保留材质与数量。
            try {
                display = new ItemStack(item.getType(), Math.max(1, item.getAmount()));
            } catch (Throwable alsoFailed) {
                // 连 Material 都不可读时返回 null，由调用方决定如何展示；发放仍使用原物品。
                return null;
            }
        }
        try {
            ItemMeta meta = display.getItemMeta();
            if (meta != null) {
                List<String> lore = meta.hasLore() ? new ArrayList<String>(meta.getLore())
                        : new ArrayList<String>();
                lore.add(Text.color("&a已收入背包"));
                meta.setLore(lore);
                display.setItemMeta(meta);
            }
        } catch (Throwable ignored) {
            // 展示副本失败时保留可用的基础副本，发放流程继续。
        }
        return display;
    }

    /** 把物品放进格子；任何单件异常都必须保证物品不丢失、会话能正常收尾。 */
    private void placeRevealed(int slot, ItemStack item) {
        revealedFlags[slot] = true;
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

    // ============================================================
    //  结束
    // ============================================================

    /** 全部揭示完毕 */
    private void finishSearch() {
        if (finished || ended) {
            return;
        }
        finished = true;
        cancelTaskSafely();
        // 先落冷却再关闭经验条/发奖励：即使进度条关闭或第三方奖励 API 抛异常，
        // 这次搜刮也已计入冷却，不会因为异常被玩家重复刷取。
        markLootedSafely();
        closeDisplaySafely(true);
        awardExtrasSafely();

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
    private void pruneMissingCollectables() {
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
    private void cancelTaskSafely() {
        Scheduler.TaskHandle close = closeTask;
        if (close != null) {
            try {
                close.cancel();
            } catch (Throwable ignored) {
                // 关闭任务可能已经自然执行
            }
            closeTask = null;
        }
        if (task != null) {
            try {
                task.cancel();
            } catch (Throwable ignored) {
                // 任务可能已经自然结束
            }
            task = null;
        }
    }

    /** 关闭进度条；showComplete=false 时用于取消/下线，不把进度条刷成“完成”。 */
    private void closeDisplaySafely(boolean showComplete) {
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
    private void markLootedSafely() {
        if (point == null || !cooldownDone.compareAndSet(false, true)) {
            return;
        }
        try {
            // 使用会话创建时绑定的表，而不是 point 当前可能被重载/改绑后的表。
            plugin.getSearchManager().markLooted(point, player, table);
        } catch (Throwable exception) {
            plugin.getLogger().warning("记录搜刮冷却失败: " + exception.getMessage());
        }
    }

    /** 退还开箱花费；经济插件异常不能阻断后续清理。 */
    private void refundCostSafely() {
        if (cost <= 0.0D || !VaultHook.isEnabled()
                || !refundDone.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!VaultHook.deposit(player, cost)) {
                plugin.getLogger().warning("退还搜刮花费失败，玩家: " + player.getName()
                        + "，金额: " + cost);
            }
        } catch (Throwable exception) {
            plugin.getLogger().warning("退还搜刮花费异常: " + exception.getMessage());
        }
    }

    /** 发奖；第三方命令/经济 API 异常不能阻断后续清理。 */
    private void awardExtrasSafely() {
        if (!awardDone.compareAndSet(false, true)) {
            return;
        }
        try {
            awardExtras();
        } catch (Throwable exception) {
            plugin.getLogger().warning("发放搜刮额外奖励失败: " + exception.getMessage());
        }
    }

    /** 安排关闭；玩家区域调度器不可用时立即关闭，避免已完成界面永久停留。 */
    private void scheduleClose(long delayTicks) {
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
    private void awardExtras() {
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
    private void breakPointBlock() {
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

    private void breakPointBlockNow() {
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
                if (!com.xrsearch.hook.CraftEngineHook.removeCustomBlock(virtualBlock)
                        && com.xrsearch.hook.CraftEngineHook.isCustomBlock(virtualBlock)) {
                    // 只有确认还是 CE 自定义方块时才兜底置空气，
                    // 防止玩家在搜刮期间把方块换成普通方块后被误删。
                    virtualBlock.setType(Material.AIR);
                }
            } else if (com.xrsearch.hook.ItemsAdderHook.isCustomBlock(virtualBlock)) {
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
                if (!com.xrsearch.hook.CraftEngineHook.removeCustomBlock(block)) {
                    block.setType(Material.AIR);
                }
                // 完成流程中本会话仍占着点位锁；普通 unlinkPoint 会拒绝“正在搜刮”，
                // 导致方块已空气但 points.yml 仍保留点位。使用会话专用入口精确移除。
                plugin.getSearchManager().unlinkPointAfterSession(point);
            }
        } catch (Throwable ignored) {
            // 忽略
        }
    }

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
                org.bukkit.inventory.Inventory open = player.getOpenInventory().getTopInventory();
                top = String.valueOf(open);
                same = open == inventory;
            } catch (Throwable ignored) {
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

    /** 结束路径的兜底：Folia 全局线程/玩家已离线时读取背包可能失败，但清理不能中断。 */
    private void settleRemainingItemsSafely() {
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
    private void handleRemainingItems() {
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

    private void dropItem(ItemStack item) {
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
    private void giveItem(ItemStack item) {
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

    private void closeInventory() {
        closing = true;
        // 只关闭「属于自己的」界面：旧会话延迟关闭时可能已经把
        // 玩家新开的搜刮界面关掉，必须先确认当前界面还是本会话的
        if (isViewing()) {
            try {
                player.closeInventory();
            } catch (Throwable ignored) {
                // 忽略
            }
        }
        endQuietly();
    }

    /** 玩家当前打开的界面是否仍是本次会话的界面 */
    private boolean isViewing() {
        if (player == null || !player.isOnline()) {
            return false;
        }
        try {
            org.bukkit.inventory.InventoryHolder topHolder =
                    player.getOpenInventory().getTopInventory().getHolder();
            return topHolder instanceof SearchHolder
                    && ((SearchHolder) topHolder).getSession() == this;
        } catch (Throwable ignored) {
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
                } catch (Throwable ignored) {
                    // 玩家已下线或当前线程不能读取界面时忽略
                }
            }
            if (viewing) {
                // 意外异常/重载兜底：界面还开着但没有任务时，主动关闭本会话界面，
                // 不能把玩家留在一个不会再响应的 GUI 里。
                closing = true;
                try {
                    player.closeInventory();
                } catch (Throwable ignored) {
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
                plugin.getSearchManager().removeSession(player, this);
            } catch (Throwable exception) {
                plugin.getLogger().warning("移除搜刮会话失败: " + exception.getMessage());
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
    private void releaseSessionReferences() {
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
        } catch (Throwable ignored) {
            // 释放引用失败不影响会话已经进入终态
        }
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
