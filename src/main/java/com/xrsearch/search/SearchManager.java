package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.loot.ConditionChecker;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.storage.Storage;
import com.xrsearch.util.FileUtil;
import com.xrsearch.util.ItemUtil;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.Location;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import com.xrsearch.api.event.XrSearchEvent;
import com.xrsearch.util.Text;
import com.xrsearch.api.event.XrLootEvent;

/**
 * 搜刮点管理器。
 * <p>
 * 负责搜刮点的增删改查、持久化，以及冷却时间的计算。
 * 冷却分两种：
 * <ul>
 *   <li>全局模式（global: true）：整个服务器共享，记录在搜刮点上</li>
 *   <li>个人模式（global: false）：每位玩家独立，记录在 Storage 中</li>
 * </ul>
 */
public class SearchManager extends SearchManagerPointLayer {

    public SearchManager(XrSearchContext plugin, Storage storage) {
        this.plugin = plugin;
        this.storage = storage;
        this.settings = plugin.getSettings();
        this.file = new File(plugin.getDataFolder(), "points.yml");
        this.persistence = new SearchPersistence(plugin.getLogger(), file, points, fallback);
    }

    /** P1-01：当前等待人工对账的领奖记录（无法从余额/回执确认经济状态的 WITHDRAWING）。 */
    @Override
    public java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pendingReconciliations() {
        return super.pendingReconciliations();
    }

    /** P1-01：指定 operationId 是否仍在人工对账队列中。 */
    @Override
    public boolean isPendingReconciliation(String operationId) {
        return super.isPendingReconciliation(operationId);
    }

    /** P1-01：管理员显式处理一条未决领奖（refund=确认已扣费并退款一次，writeoff=核销不退款）。 */
    @Override
    public boolean resolveReconciliation(String operationId, boolean refund, String actor) {
        return super.resolveReconciliation(operationId, refund, actor);
    }

    /** P0-01 r8/r9：显式人工核对确认退款已到账，只补 REFUNDED 终态不再加款（写审计文件）。 */
    @Override
    public boolean confirmRefundCredited(String operationId, String actor) {
        return super.confirmRefundCredited(operationId, actor);
    }

    /**
     * P0-01 r9：显式人工核对确认退款已到账（三态结果）。含审计 fsync/WAL 写入，
     * 必须在后台/异步线程调用；服务器主线程/区域线程入口最开头立即返回 REJECTED 且无 IO/Vault/余额/WAL 变更。
     */
    @Override
    public ManualReconciliationResult confirmRefundCreditedResult(String operationId, String actor) {
        return super.confirmRefundCreditedResult(operationId, actor);
    }

    /** P0-01 r8/r9：显式人工核对确认未退款，原子消费唯一一次重试后最多调用一次 deposit（写审计文件）。 */
    @Override
    public boolean confirmRefundNotCreditedAndRetry(String operationId, String actor) {
        return super.confirmRefundNotCreditedAndRetry(operationId, actor);
    }

    /**
     * P0-01 r9：显式人工核对确认未退款（三态结果）。只有 REFUNDING 会先原子落盘
     * REFUNDING→REFUND_RETRYING 再重试一次；REFUND_RETRYING 重复确认立即 REJECTED 且绝不调用 deposit。
     * 含审计 fsync/WAL 写入/Vault 调用，必须在后台/异步线程调用；服务器主线程/区域线程入口最开头
     * 立即返回 REJECTED 且无 IO/Vault/余额/WAL 变更。
     */
    @Override
    public ManualReconciliationResult confirmRefundNotCreditedAndRetryResult(String operationId, String actor) {
        return super.confirmRefundNotCreditedAndRetryResult(operationId, actor);
    }

    /** P2-01：人工确认已到账的异步包装（任意线程可调用，实际 IO/Vault 在异步线程执行）。 */
    @Override
    public void confirmRefundCreditedAsync(String operationId, String actor,
                                           java.util.function.Consumer<ManualReconciliationResult> callback) {
        super.confirmRefundCreditedAsync(operationId, actor, callback);
    }

    /** P2-01：人工确认未退款并唯一重试的异步包装（任意线程可调用，实际 IO/Vault 在异步线程执行）。 */
    @Override
    public void confirmRefundNotCreditedAndRetryAsync(String operationId, String actor,
                                                      java.util.function.Consumer<ManualReconciliationResult> callback) {
        super.confirmRefundNotCreditedAndRetryAsync(operationId, actor, callback);
    }

    /** r10：独立人工核对记录某次未决 attempt 实际未入账（REFUND_RETRYING/UNKNOWN→FAILED，不调用 Vault）。 */
    @Override
    public ManualReconciliationResult confirmRefundAttemptFailedResult(String operationId, String actor,
                                                                        String reason) {
        return super.confirmRefundAttemptFailedResult(operationId, actor, reason);
    }

    /** r10：独立人工核对的 boolean 兼容包装（SETTLED 返回 true）。 */
    @Override
    public boolean confirmRefundAttemptFailed(String operationId, String actor, String reason) {
        return super.confirmRefundAttemptFailed(operationId, actor, reason);
    }

    /** r10：独立人工核对的异步包装（任意线程可调用，实际 IO/WAL 在异步线程执行）。 */
    @Override
    public void confirmRefundAttemptFailedAsync(String operationId, String actor, String reason,
                                                java.util.function.Consumer<ManualReconciliationResult> callback) {
        super.confirmRefundAttemptFailedAsync(operationId, actor, reason, callback);
    }

    /**
     * 删除战利品表前取得独占闸门。
     * <p>
     * 写锁会等待所有正在创建中的搜刮会话完成 open()，随后再检查活动会话；
     * 只要返回 true，命令线程在 endTableDelete() 之前都持有写锁，新玩家无法在这段时间
     * 用已删除的表创建会话。这样“检查没人在搜 → 另一个玩家刚好开箱 → 删表”的窗口被彻底关闭。
     * <p>
     * 必须在同一线程配对调用 {@link #endTableDelete()}，建议放在 finally。
     */
    public boolean beginTableDelete(String tableName) {
        if (tableName == null || tableName.trim().isEmpty()) {
            return false;
        }
        // 成功时故意把写锁交给调用方，由 endTableDelete() 释放；
        // 拒绝或异常时立即释放，否则一次拒绝就会永久锁住重载与删表。
        lockTableDeleteGate();
        boolean allowed;
        try {
            allowed = !reloading && !hasActiveSessionForTable(tableName);
        } catch (RuntimeException failure) {
            unlockTableDeleteGate();
            throw failure;
        } catch (Error failure) {
            unlockTableDeleteGate();
            throw failure;
        }
        if (allowed) {
            return true;
        }
        unlockTableDeleteGate();
        return false;
    }

    private void lockTableDeleteGate() {
        reloadGate.writeLock().lock();
    }

    private void unlockTableDeleteGate() {
        reloadGate.writeLock().unlock();
    }

    /** 结束删表独占闸门；未持有写锁时安全返回。 */
    public void endTableDelete() {
        if (reloadGate.writeLock().isHeldByCurrentThread()) {
            unlockTableDeleteGate();
        }
    }

    /**
     * 以预览方式打开一张表的搜刮界面（/xrs touch）。
     * <p>
     * 预览不写冷却、不扣费、不检查空手与领地，仅用于管理员验收界面和品质节奏。
     *
     * @param key      预览会话键，例如 ani:<uuid>:<random>
     * @param location 粒子与距离判断的位置
     */
    public boolean startPreviewSearch(Player player, String key, String tableName, Location location) {
        if (player == null) {
            return false;
        }
        LootTable table = plugin.getLootManager().getTable(tableName);
        if (table == null || !table.isEnabled()) {
            plugin.getMessages().send(player, "command.not-found", "table", tableName);
            return false;
        }
        Location target = location == null ? player.getLocation() : location;
        SearchPoint point = SearchPoint.virtual(key, target, table.getName(), true);
        // 预览跳过“必须空手”检查，管理员可以手持任意物品查看界面。
        boolean started = startSearch(player, point, true);
        // 预览不写 virtual-tables；CE/IA 的虚拟键由 markLooted() 在记录冷却时落盘。
        return started;
    }

    /**
     * 玩家右键搜刮点，开始一次搜索。
     */
    public boolean startSearch(Player player, SearchPoint point) {
        return startSearch(player, point, false);
    }

    /**
     * 开始一次搜索。
     *
     * @param ignoreEmptyHand 预览来源为 true，避免“必须空手”拦住管理员预览
     */
    public boolean startSearch(Player player, SearchPoint point, boolean ignoreEmptyHand) {
        if (player == null || point == null) {
            return false;
        }
        // 重载期间直接拒绝；这个快速检查发生在拿读锁之前，避免 Folia 区域线程
        // 阻塞在写锁/读锁上，而重载线程又等该区域线程执行取消任务。
        if (reloading) {
            plugin.getMessages().send(player, "search.failed");
            return false;
        }
        // 读锁覆盖“重载检查 + 创建会话 + 打开界面”的完整区间。
        // 只检查一个 volatile 布尔值会在检查与 open() 之间留下重载窗口。
        reloadGate.readLock().lock();
        try {
            if (reloading) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
            // 同一玩家的并发入口（右键 + 命令预览 + 自动绑定）只能有一个真正进入创建流程。
            UUID playerId = player.getUniqueId();
            SessionRegistry.StartingLease lease = sessions.beginStarting(playerId);
            if (lease == null) {
                plugin.getMessages().send(player, "search.already-open");
                return false;
            }
            final long generation = lease.generation;
            // 超时兜底：Folia 玩家退出时 EntityScheduler 可能返回空句柄而不抛异常，
            // 必须由超时任务释放 starting、点位锁与跨服占位（P0-05）。
            try {
                Scheduler.runLater(new Runnable() {
                    @Override
                    public void run() {
                        cleanupExpiredStarting();
                    }
                }, 200L);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:185", t);
                // 无调度器测试环境由显式 cleanupExpiredStarting 覆盖
            }
            // handedOff=true 表示冷却查询走异步，starting 标记由回调 continuation 的 finally 清除；
            // 否则由本方法 finally 立即清除（YAML 默认同步回调路径保持原有行为）。
            final boolean[] handedOff = {false};
            try {
                return startSearchInternal(player, point, ignoreEmptyHand, playerId, handedOff, generation);
            } catch (Throwable exception) {
                // 外部事件、物品构建或第三方 API 的意外异常不能把玩家永久卡在“正在搜刮”。
                plugin.getLogger().log(Level.WARNING, "创建搜刮会话失败: " + exception.getMessage(), exception);
                // 不持有会话时，抢到的点位锁必须释放；否则该容器会永久锁给这个 UUID。
                if (!sessions.containsKey(playerId) && sessions.clearStarting(playerId, generation)) {
                    releasePointLock(point.key(), playerId);
                }
                try {
                    plugin.getMessages().send(player, "search.failed");
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:202", t);
                    // 玩家刚好下线
                }
                return false;
            } finally {
                if (!handedOff[0]) {
                    sessions.clearStarting(playerId, generation);
                }
            }
        } finally {
            reloadGate.readLock().unlock();
        }
    }

    /**
     * 原子地取点位锁。检查会话表、清理同 UUID 的陈旧锁、写入新锁必须在同一监视器内完成；
     * 否则 removeSession 的点位锁清理会与新会话取锁交错。
     *
     * @return false 表示同一点位已被其他玩家占用，或该玩家已经有会话
     */
    private boolean acquirePointLock(String pointKey, UUID playerId) {
        if (pointKey == null || playerId == null) {
            return false;
        }
        return pointLocks.acquire(pointKey, playerId, pointLockMonitor, sessions);
    }

    /** 释放点位锁；与 acquirePointLock/removeSession 共用同一把监视器。 */
    private void releasePointLock(String pointKey, UUID playerId) {
        if (pointKey == null || playerId == null) {
            return;
        }
        pointLocks.release(pointKey, playerId, pointLockMonitor);
    }

    private boolean startSearchInternal(Player player, SearchPoint point, boolean ignoreEmptyHand,
                                        UUID playerId, boolean[] handedOff, long generation) {
        // 重载会在事件取点与下一 tick 真正开始之间替换点位对象；
        // 物理点必须用当前 map 里的对象，否则旧对象上的全服冷却无法写回 points.yml。
        if (!point.isVirtual()) {
            SearchPoint currentPoint = points.get(point.key());
            if (currentPoint == null) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
            point = currentPoint;
        }
        List<LootTable> tables = resolveTables(point.getTable());
        if (tables.isEmpty()) {
            plugin.getMessages().send(player, "command.not-found", "table", point.getTable());
            return false;
        }
        LootTable table = tables.get(0);
        // resolveTables 已经逐张检查过；这里在真正抽奖前再检查一次，
        // 覆盖“解析完成后管理员在 GUI/网页把副表禁用”的并发窗口。
        for (LootTable candidate : tables) {
            if (!candidate.isEnabled()) {
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
        }
        if (!player.hasPermission("xrsearch.use")) {
            plugin.getMessages().send(player, "general.no-permission");
            return false;
        }
        if (sessions.containsKey(playerId)) {
            plugin.getMessages().send(player, "search.already-open");
            return false;
        }
        if (!point.isEnabled()) {
            plugin.getMessages().send(player, "search.failed");
            return false;
        }
        // 多表点位会同时抽取所有表，因此每一张表的权限与条件都必须满足；
        // 只检查第一张表会让无权限玩家拿到副表奖励。
        for (LootTable candidate : tables) {
            String candidatePermission = candidate.getPermission();
            if (candidatePermission != null && !candidatePermission.isEmpty()
                    && !player.hasPermission(candidatePermission)) {
                plugin.getMessages().send(player, "search.need-permission");
                Compat.playSound(player, settings.sound("denied"), 1.0F, 1.0F);
                return false;
            }
            String failedCondition = ConditionChecker.firstFailure(candidate.getConditions(), player);
            if (failedCondition != null) {
                plugin.getMessages().send(player, "search.need-permission");
                if (settings.debug) {
                    settings.debug("条件未满足: " + failedCondition + " 表: " + candidate.getName()
                            + " 玩家: " + player.getName());
                }
                Compat.playSound(player, settings.sound("denied"), 1.0F, 1.0F);
                return false;
            }
        }
        if (!ignoreEmptyHand && settings.requireEmptyHand
                && !ItemUtil.isAir(Compat.getItemInMainHand(player))) {
            plugin.getMessages().send(player, "search.need-empty-hand");
            return false;
        }
        if (settings.sneakToLoot && !player.isSneaking()) {
            plugin.getMessages().send(player, "search.need-sneak");
            return false;
        }
        // 对外 API 事件：允许其它插件取消本次搜刮
        XrSearchEvent searchEvent =
                new XrSearchEvent(player, point, table);
        try {
            Bukkit.getPluginManager().callEvent(searchEvent);
        } catch (Throwable exception) {
            // 外部监听器异常不能把整个搜刮线程打断；记录后按“未取消”继续。
            plugin.getLogger().log(Level.WARNING, "XrSearchEvent 监听器异常: " + exception.getMessage(), exception);
        }
        if (searchEvent.isCancelled()) {
            return false;
        }

        // 预览（/xrs test、/xrs aniget、/xrs anigive）只验证界面与品质节奏，
        // 不扣费、不写冷却；有 cost 的表在预览时也不能悄悄扣钱。
        double cost = point.isPreview() ? 0.0D : totalCost(tables);
        if (cost > 0) {
            if (!VaultHook.isEnabled()) {
                plugin.getMessages().send(player, "general.no-economy");
                return false;
            }
            if (!VaultHook.has(player, cost)) {
                plugin.getMessages().send(player, "search.not-enough-money",
                        "cost", String.valueOf(cost),
                        "balance", String.valueOf(VaultHook.getBalance(player)));
                return false;
            }
        }

        // 先占点位锁，再查询冷却/抽奖：否则两个玩家同时打开同一个箱子会各自触发
        // XrSearchEvent/XrLootEvent 并各自抽一次奖，失败者随后才收到 busy，
        // 外部监听器与随机数已经被无意义地消费。
        return tryStart(player, point, tables, table, cost, playerId, handedOff, generation);
    }

    /** 跨服占位最短 TTL：覆盖一次正常开箱与结算，崩溃后最多等待该时间自动释放。 */
    private static final long RESERVATION_TTL_MIN_MILLIS = 120000L;

    /**
     * 占锁后进入冷却/跨服占位流程：
     * SQL 存储先在后台事务中原子占位（同一目标全服唯一 operationId），占位成功后再异步读取冷却；
     * 读库与占位的回调都通过 Scheduler.runFor(player, ...) 切回玩家区域继续扣费/抽奖/session.open。
     */
    private boolean tryStart(final Player player, final SearchPoint point, final List<LootTable> tables,
                             final LootTable table, final double cost, final UUID playerId,
                             final boolean[] handedOff, final long generation) {
        if (!acquirePointLock(point.key(), playerId)) {
            sessions.clearStarting(playerId, generation);
            if (sessions.containsKey(playerId)) {
                plugin.getMessages().send(player, "search.already-open");
            } else {
                plugin.getMessages().send(player, "search.busy");
            }
            Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
            return false;
        }
        sessions.bindStarting(playerId, generation, point.key(), null, null);
        final long now = System.currentTimeMillis();
        final UUID cooldownUuid = table.isGlobal() ? GLOBAL_UUID : playerId;
        // 预览或 reset-time=0 的表没有冷却，不需要查库/占位；直接同步走原流程。
        if (point.isPreview() || table.getResetMillis() == 0) {
            return completeTryStart(player, point, tables, table, cost, playerId, 0L, now, null, generation, handedOff);
        }
        handedOff[0] = true;
        if (storage.supportsCrossServerReservations()
                && !player.hasPermission("xrsearch.bypass")) {
            final String operationId = UUID.randomUUID().toString();
            sessions.bindStarting(playerId, generation, point.key(), operationId, cooldownUuid);
            final long ttlMillis = Math.max(RESERVATION_TTL_MIN_MILLIS,
                    Math.max(0L, table.effectiveSearchMillis(settings)) + RESERVATION_TTL_MIN_MILLIS);
            plugin.getMessages().send(player, "search.loading");
            final Thread caller = Thread.currentThread();
            final boolean[] syncDone = {false};
            final boolean[] syncResult = {false};
            try {
                storage.tryReserveAsync(cooldownUuid, point.key(), storage.serverId(),
                        operationId, now, ttlMillis, new Consumer<Boolean>() {
                            @Override
                            public void accept(final Boolean granted) {
                                final Runnable continuation = new Runnable() {
                                    @Override
                                    public void run() {
                                        boolean started = false;
                                        if (!sessions.isStartingGeneration(playerId, generation)) {
                                            storage.releaseReservationAsync(cooldownUuid, point.key(), operationId);
                                            return;
                                        }
                                        if (!Boolean.TRUE.equals(granted)) {
                                            handleReservationDenied(player, point, playerId, generation);
                                        } else {
                                            started = readLastLootAndContinue(player, point, tables, table,
                                                    cost, playerId, cooldownUuid, now, operationId, generation, handedOff);
                                        }
                                        if (Thread.currentThread() == caller) {
                                            syncResult[0] = started;
                                        }
                                    }
                                };
                                if (Thread.currentThread() == caller) {
                                    continuation.run();
                                    syncDone[0] = true;
                                } else {
                                    try {
                                        Scheduler.TaskHandle handle = Scheduler.runFor(player, continuation);
                                        if (handle == null || !handle.isScheduled()) {
                                            // Folia 玩家退出时 runFor 返回空句柄而不抛异常（P0-05）。
                                            cleanupDispatchFailure(player, point, playerId, generation,
                                                    cooldownUuid, point.key(), operationId,
                                                    new IllegalStateException("目标玩家区域任务未调度（玩家可能已退出）"));
                                        }
                                    } catch (Throwable failure) {
                                        cleanupDispatchFailure(player, point, playerId, generation,
                                                cooldownUuid, point.key(), operationId, failure);
                                    }
                                }
                            }
                        });
            } catch (Throwable failure) {
                cleanupDispatchFailure(player, point, playerId, generation,
                        cooldownUuid, point.key(), operationId, failure);
                return false;
            }
            return syncDone[0] ? syncResult[0] : true;
        }
        return readLastLootAndContinue(player, point, tables, table, cost, playerId,
                cooldownUuid, now, null, generation, handedOff);
    }

    /** 异步冷却查询并在回调里切回玩家区域；reservationId 为 null 表示未启用跨服占位。 */
    private boolean readLastLootAndContinue(final Player player, final SearchPoint point,
                                            final List<LootTable> tables, final LootTable table,
                                            final double cost, final UUID playerId,
                                            final UUID cooldownUuid, final long now,
                                            final String reservationId, final long generation,
                                            final boolean[] handedOff) {
        if (storage.isCooldownAsync()) {
            // 异步查库期间给玩家反馈，同时 sessions.starting 已冻结重复交互入口。
            plugin.getMessages().send(player, "search.loading");
        }
        final Thread caller = Thread.currentThread();
        final boolean[] syncHandled = {false};
        final boolean[] syncResult = {false};
        readLastLootAsync(cooldownUuid, point.key(), new Consumer<Long>() {
            @Override
            public void accept(final Long resolved) {
                final long last = resolved == null ? Storage.ERROR : resolved.longValue();
                final Runnable continuation = new Runnable() {
                    @Override
                    public void run() {
                        boolean result = completeTryStart(player, point, tables, table, cost, playerId,
                                last, now, reservationId, generation, handedOff);
                        if (Thread.currentThread() == caller) {
                            syncResult[0] = result;
                        }
                    }
                };
                if (Thread.currentThread() == caller) {
                    continuation.run();
                    syncHandled[0] = true;
                } else {
                    try {
                        Scheduler.TaskHandle handle = Scheduler.runFor(player, continuation);
                        if (handle == null || !handle.isScheduled()) {
                            cleanupDispatchFailure(player, point, playerId, generation,
                                    cooldownUuid, point.key(), reservationId,
                                    new IllegalStateException("目标玩家区域任务未调度（玩家可能已退出）"));
                        }
                    } catch (Throwable failure) {
                        cleanupDispatchFailure(player, point, playerId, generation,
                                cooldownUuid, point.key(), reservationId, failure);
                    }
                }
            }
        });
        return syncHandled[0] ? syncResult[0] : true;
    }

    /** 跨服占位竞争失败：释放点位锁与 starting 标记，提示 busy。 */
    private void handleReservationDenied(Player player, SearchPoint point, UUID playerId, long generation) {
        if (sessions.clearStarting(playerId, generation)) {
            releasePointLock(point.key(), playerId);
        }
        try {
            if (player != null && player.isOnline()) {
                plugin.getMessages().send(player, "search.busy");
                Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:491", t);
            // 玩家已离线
        }
    }

    /** 异步回调切回玩家区域后的实际开箱流程：重新校验快照，再扣费/抽奖/打开会话。 */
    private boolean completeTryStart(final Player player, final SearchPoint initialPoint,
                                     final List<LootTable> tables, final LootTable table,
                                     final double cost, final UUID playerId,
                                     final long last, final long now,
                                     final String reservationId, final long generation,
                                     final boolean[] handedOff) {
        final UUID reservationOwner = table.isGlobal() ? GLOBAL_UUID : playerId;
        boolean reservationTransferred = false;
        boolean asyncHandedOff = false;
        // 超时/退出清理后的迟到回调不得再开会话或触碰已释放的点位锁（P0-05）。
        if (!sessions.isStartingGeneration(playerId, generation)) {
            if (reservationId != null) {
                try {
                    storage.releaseReservationAsync(reservationOwner, initialPoint.key(), reservationId);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:509", t);
                    // 占位按 TTL 过期
                }
            }
            return false;
        }
        final boolean inlineLockHeld = reloadGate.getReadHoldCount() > 0;
        if (!inlineLockHeld) {
            reloadGate.readLock().lock();
        }
        try {
            if (reloading || !player.isOnline()) {
                releasePointLock(initialPoint.key(), playerId);
                if (player.isOnline()) {
                    plugin.getMessages().send(player, "search.failed");
                }
                return false;
            }
            SearchPoint point = initialPoint;
            if (!point.isVirtual()) {
                SearchPoint currentPoint = points.get(point.key());
                // 异步查库期间释放过读锁，点位可能被重载替换/解绑；旧对象不能继续用于结算。
                if (currentPoint == null || currentPoint != point) {
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "search.failed");
                    return false;
                }
            }
            for (LootTable candidate : tables) {
                LootTable currentTable = plugin.getLootManager().getTable(candidate.getName());
                if (currentTable != candidate || !candidate.isEnabled()) {
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "search.failed");
                    return false;
                }
            }
            long lockedCooldown = remainingFromLast(point, player, last, now);
            if (lockedCooldown > 0 && !player.hasPermission("xrsearch.bypass")) {
                releasePointLock(point.key(), playerId);
                String path = table.isGlobal() ? "search.cooldown-global" : "search.cooldown";
                plugin.getMessages().send(player, path,
                        "time", Text.formatTime(lockedCooldown));
                Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
                return false;
            }

            // 抽取战利品（支持同一容器绑定多张表，逐表汇总）
            RollResult result = new RollResult();
            for (LootTable lootTable : tables) {
                result.merge(plugin.getLootManager().getRoller().roll(lootTable, player, plugin.getLootManager()));
            }
            // 全局公共奖池
            if (settings.globalLootEnabled) {
                for (String globalName : settings.globalLootTables) {
                    LootTable global = plugin.getLootManager().getTable(globalName);
                    if (global != null && global.isEnabled() && global.isAvailableTo(player)) {
                        result.merge(plugin.getLootManager().getRoller().roll(global, player, plugin.getLootManager()));
                    }
                }
            }
            if (result.isEmpty()) {
                releasePointLock(point.key(), playerId);
                plugin.getMessages().send(player, "search.empty");
                Compat.playSound(player, settings.sound("fail"), 1.0F, 1.0F);
                return false;
            }

            // 对外 API 事件：允许其它插件修改或取消战利品
            XrLootEvent lootEvent =
                    new XrLootEvent(player, table, result);
            try {
                Bukkit.getPluginManager().callEvent(lootEvent);
            } catch (Throwable exception) {
                plugin.getLogger().log(Level.WARNING, "XrLootEvent 监听器异常: " + exception.getMessage(), exception);
            }
            // 外部插件可以直接操作事件里的物品/命令列表，事件结束后必须重新校正上限与品质对齐，
            // 否则超过 45 件时会话永远无法完成，或者金额/命令无界增长。
            result.normalize();
            if (lootEvent.isCancelled() || lootEvent.getResult().isEmpty()) {
                releasePointLock(point.key(), playerId);
                return false;
            }

            // P0-03/P0-01：非预览领奖建立唯一 operationId 的持久 WAL。服务器主线程/区域线程
            // 绝不在这里等待磁盘：转为异步 WAL fence（BEGIN -> WITHDRAWING -> PAID），全部成功后
            // 才切回玩家区域线程打开界面；测试/后台线程保留同步兼容路径。
            final boolean claimTracked = !point.isPreview();
            final String claimOperationId = claimTracked ? UUID.randomUUID().toString() : null;
            if (claimTracked && ServerThreads.isServerThread()) {
                ClaimStartContext asyncContext = new ClaimStartContext(player, point, tables, table,
                        result, cost, playerId, now, reservationId, reservationOwner,
                        claimOperationId, generation);
                asyncHandedOff = true;
                handedOff[0] = true;
                activeClaimOperations.add(claimOperationId);
                submitClaimBeginAsync(asyncContext, Thread.currentThread());
                return true;
            }
            if (claimTracked) {
                activeClaimOperations.add(claimOperationId);
                if (!storage.beginClaimNow(claimOperationId, playerId, point.key(), now, cost)) {
                    activeClaimOperations.remove(claimOperationId);
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "search.failed");
                    return false;
                }
                // P0-02：真正扣费前持久化 WITHDRAWING + 扣费前余额快照（operationId 经济账本），
                // 恢复时据此区分未扣费/已扣费/余额无法确认，避免扣费前崩溃重复退款。
                double balanceBefore = cost > 0 ? VaultHook.balanceOrNaN(player) : Double.NaN;
                if (cost > 0 && Double.isNaN(balanceBefore)) {
                    // P1-01 fail-closed：读不到扣费前余额时不能把 NaN 快照写成 WITHDRAWING，
                    // 否则崩溃恢复无法判断是否已扣费，会凭空退款。直接回滚 BEGIN，不扣费。
                    plugin.getLogger().warning("无法读取扣费前余额，按 fail-closed 中止本次领奖"
                            + "（不写 WITHDRAWING、不调用扣费）: op=" + claimOperationId
                            + " 玩家=" + player.getName() + " 金额=" + cost);
                    storage.rollbackClaimNow(claimOperationId);
                    activeClaimOperations.remove(claimOperationId);
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "general.no-economy");
                    return false;
                }
                if (cost > 0 && !storage.markClaimWithdrawingNow(claimOperationId, balanceBefore)) {
                    storage.rollbackClaimNow(claimOperationId);
                    activeClaimOperations.remove(claimOperationId);
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "search.failed");
                    return false;
                }
            }
            // 扣费。paid 必须在 try 外可见：扣费成功后哪怕只是提示消息抛异常，
            // 也必须走退款路径，不能让窄窗口异常吞掉玩家的钱。
            boolean paid = false;
            if (cost > 0) {
                int withdrawStatus = VaultHook.withdrawStatus(player, cost);
                if (withdrawStatus != VaultHook.WITHDRAW_SUCCESS) {
                    if (claimTracked) {
                        if (withdrawStatus == VaultHook.WITHDRAW_UNKNOWN) {
                            // 经济插件抛异常：无法确认是否已扣款，禁止回滚，保留未决等恢复确认。
                            plugin.getLogger().warning("扣费调用异常，无法确认经济状态，保留未决记录待恢复: op="
                                    + claimOperationId + " 玩家=" + player.getName() + " 金额=" + cost);
                        } else {
                            storage.rollbackClaimNow(claimOperationId);
                        }
                        activeClaimOperations.remove(claimOperationId);
                    }
                    releasePointLock(point.key(), playerId);
                    plugin.getMessages().send(player, "general.no-economy");
                    return false;
                }
                paid = true;
            }
            if (claimTracked && !storage.markClaimPaidNow(claimOperationId)) {
                // WAL 写失败时执行补偿：只有退款回执明确成功才允许回滚；
                // 退款 false/异常必须保留未决已扣费记录供恢复重试，绝不丢单。
                boolean refunded = !paid;
                if (paid) {
                    if (VaultHook.isEnabled()) {
                        try {
                            refunded = VaultHook.deposit(player, cost);
                        } catch (Throwable refundFailure) {
                            plugin.getLogger().warning("PAID WAL 失败后退款异常: " + refundFailure.getMessage());
                        }
                    } else {
                        plugin.getLogger().warning("PAID WAL 失败时 Vault 未启用，保留未决记录待恢复");
                    }
                }
                if (refunded) {
                    storage.rollbackClaimNow(claimOperationId);
                } else if (paid) {
                    plugin.getLogger().warning("PAID WAL 失败且退款未确认成功，保留未决记录待恢复: op="
                            + claimOperationId + " 玩家=" + player.getName() + " 金额=" + cost);
                    // 若只是瞬间写失败，尽力把已扣费状态推进到 PAID；仍失败则留在 WITHDRAWING，
                    // 两种状态都会被恢复逻辑按“已扣费待恢复”处理。
                    try {
                        storage.markClaimPaidNow(claimOperationId);
                    } catch (Throwable keepFailure) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:647", keepFailure);
                    }
                }
                activeClaimOperations.remove(claimOperationId);
                releasePointLock(point.key(), playerId);
                plugin.getMessages().send(player, "search.failed");
                return false;
            }

            SearchSession session = null;
            try {
                if (paid) {
                    plugin.getMessages().send(player, "search.paid", "cost", String.valueOf(cost));
                }
                session = new SearchSession(plugin, player, point, table, result, cost);
                if (claimTracked) {
                    session.assignClaim(claimOperationId, playerId, point.key());
                }
                if (reservationId != null) {
                    session.assignReservation(reservationId, reservationOwner, point.key());
                    reservationTransferred = true;
                }
                // 正常路径下这里必为空；一旦已有会话，绝不能用 put 覆盖。
                // 覆盖会让旧会话失去 map 引用，却仍持有界面/点位锁和结算责任。
                SearchSession previous = sessions.putIfAbsent(playerId, session);
                if (previous != null) {
                    // 新会话尚未 open，立即按取消路径退款。
                    // 注意：如果 previous 绑定的正是同一个点位，点位锁属于 previous；
                    // 这里无条件释放会拆掉正在进行的旧会话锁，让第三个玩家可重复开箱。
                    // 只有 previous 在不同点位时，本次 acquirePointLock 拿到的才是孤儿锁，
                    // 必须释放，避免该点位永久锁死。
                    SearchPoint previousPoint = previous.getPoint();
                    boolean samePoint = previousPoint != null
                            && point.key().equals(previousPoint.key());
                    if (!samePoint) {
                        releasePointLock(point.key(), playerId);
                    }
                    session.endQuietly();
                    activeClaimOperations.remove(claimOperationId);
                    plugin.getMessages().send(player, "search.already-open");
                    return false;
                }
                session.open();
                return true;
            } catch (Throwable exception) {
                if (session != null) {
                    // 先让会话完成退款/剩余物结算，再在 finally 中释放会话与点位锁。
                    // 反过来的顺序会让另一个玩家在本会话结算完成前抢到同一地点，
                    // 旧会话随后又把冷却/剩余物写回，形成极难复现的并发窗口。
                    try {
                        // 会话内部会关闭属于本会话的界面、退还花费并清理点位锁；
                        // 不能在 session == null 时无条件 player.closeInventory()，否则创建失败
                        // 会把玩家当前打开的其他插件界面一并关掉。
                        session.endQuietly();
                    } finally {
                        removeSession(player, session);
                        // sessions.put 本身失败时 removeSession 找不到当前会话，点位锁会残留；
                        // 确认该玩家已无会话后再释放，避免误删同一监视器内刚建立的新会话锁。
                        if (!sessions.containsKey(playerId)) {
                            releasePointLock(point.key(), playerId);
                        }
                    }
                } else {
                    sessions.remove(playerId);
                    releasePointLock(point.key(), playerId);
                }
                plugin.getLogger().log(Level.WARNING, "打开搜刮界面失败: " + exception.getMessage(), exception);
                boolean refundConfirmed = !paid;
                if (session == null && paid) {
                    refundConfirmed = false;
                    if (VaultHook.isEnabled()) {
                        try {
                            refundConfirmed = VaultHook.deposit(player, cost);
                            if (!refundConfirmed) {
                                plugin.getLogger().warning("搜刮创建失败后退款失败，玩家: " + player.getName()
                                        + "，金额: " + cost);
                            }
                        } catch (Throwable refundError) {
                            plugin.getLogger().warning("搜刮创建失败后退款异常: " + refundError.getMessage());
                        }
                    } else {
                        plugin.getLogger().warning("搜刮创建失败时 Vault 未启用，保留未决记录待恢复: op="
                                + claimOperationId);
                    }
                }
                if (session == null && claimTracked && refundConfirmed) {
                    storage.rollbackClaimNow(claimOperationId);
                }
                if (claimTracked) {
                    activeClaimOperations.remove(claimOperationId);
                }
                plugin.getMessages().send(player, "search.failed");
                return false;
            }
        } catch (Throwable exception) {
            // 外部事件、物品构建或第三方 API 的意外异常不能把玩家永久卡在“正在搜刮”。
            plugin.getLogger().log(Level.WARNING, "创建搜刮会话失败: " + exception.getMessage(), exception);
            if (!sessions.containsKey(playerId)) {
                releasePointLock(initialPoint.key(), playerId);
            }
            try {
                plugin.getMessages().send(player, "search.failed");
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:713", t);
                // 玩家刚好下线
            }
            return false;
        } finally {
            if (!asyncHandedOff) {
                if (reservationId != null && !reservationTransferred) {
                    try {
                        storage.releaseReservationAsync(reservationOwner, initialPoint.key(), reservationId);
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:721", t);
                        // 占位按 TTL 过期
                    }
                }
            }
            if (!inlineLockHeld) {
                reloadGate.readLock().unlock();
            }
            if (!asyncHandedOff) {
                sessions.clearStarting(playerId, generation);
            }
        }
    }

    // ============================================================
    //  P0-01/P0-02 异步 WAL fence 开箱（服务器主线程/区域线程零文件 IO、零阻塞）
    // ============================================================

    private static final class ClaimStartContext {
        final Player player;
        final SearchPoint initialPoint;
        final List<LootTable> tables;
        final LootTable table;
        final RollResult result;
        final double cost;
        final UUID playerId;
        final long now;
        final String reservationId;
        final UUID reservationOwner;
        final String claimOperationId;
        final long generation;
        volatile boolean charged;

        ClaimStartContext(Player player, SearchPoint initialPoint, List<LootTable> tables,
                          LootTable table, RollResult result, double cost, UUID playerId,
                          long now, String reservationId, UUID reservationOwner,
                          String claimOperationId, long generation) {
            this.player = player;
            this.initialPoint = initialPoint;
            this.tables = tables;
            this.table = table;
            this.result = result;
            this.cost = cost;
            this.playerId = playerId;
            this.now = now;
            this.reservationId = reservationId;
            this.reservationOwner = reservationOwner;
            this.claimOperationId = claimOperationId;
            this.generation = generation;
        }
    }

    private void submitClaimBeginAsync(final ClaimStartContext ctx, final Thread origin) {
        try {
            storage.beginClaimAsync(ctx.claimOperationId, ctx.playerId, ctx.initialPoint.key(),
                    ctx.now, ctx.cost, new Consumer<Boolean>() {
                        @Override
                        public void accept(final Boolean ok) {
                            resumeClaimOnPlayer(ctx, origin, new Runnable() {
                                @Override
                                public void run() {
                                    onClaimBeginDone(ctx, Boolean.TRUE.equals(ok));
                                }
                            });
                        }
                    });
        } catch (Throwable failure) {
            plugin.getLogger().warning("提交领奖 WAL BEGIN 失败: " + failure.getMessage());
            onClaimDispatchFailure(ctx, failure);
        }
    }

    private void onClaimBeginDone(final ClaimStartContext ctx, final boolean ok) {
        reloadGate.readLock().lock();
        try {
            if (!claimStartContextActive(ctx) || !ok) {
                if (ok) {
                    storage.rollbackClaimAsync(ctx.claimOperationId, null);
                }
                cleanupClaimStart(ctx, true, true);
                sendClaimStartFailed(ctx);
                return;
            }
            if (ctx.cost > 0.0D) {
                submitClaimWithdrawingAsync(ctx, Thread.currentThread());
            } else {
                submitClaimPaidAsync(ctx, Thread.currentThread());
            }
        } finally {
            reloadGate.readLock().unlock();
        }
    }

    private void submitClaimWithdrawingAsync(final ClaimStartContext ctx, final Thread origin) {
        // P1-01：扣费前余额读不到（Vault 未启用 / getBalance 抛异常）时必须 fail-closed。
        // 不能把 NaN 快照写进 WAL：崩溃恢复无法判断是否已扣费，会把“没扣过钱”的记录退款。
        double probe;
        try {
            probe = VaultHook.balanceOrNaN(ctx.player);
        } catch (Throwable failure) {
            probe = Double.NaN;
        }
        if (ctx.cost > 0.0D && Double.isNaN(probe)) {
            plugin.getLogger().warning("无法读取扣费前余额，按 fail-closed 中止本次领奖（不写 WITHDRAWING、不调用扣费）: op="
                    + ctx.claimOperationId + " 玩家=" + ctx.player.getName() + " 金额=" + ctx.cost);
            try {
                storage.rollbackClaimAsync(ctx.claimOperationId, null);
            } catch (Throwable rollbackFailure) {
                plugin.getLogger().warning("fail-closed 回滚 BEGIN 失败，保留未决记录: "
                        + rollbackFailure.getMessage());
            }
            cleanupClaimStart(ctx, true, true);
            try {
                if (ctx.player.isOnline()) {
                    plugin.getMessages().send(ctx.player, "general.no-economy");
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:claim-no-balance", t);
            }
            return;
        }
        try {
            final double balanceBefore = probe;
            storage.markClaimWithdrawingAsync(ctx.claimOperationId, balanceBefore, new Consumer<Boolean>() {
                @Override
                public void accept(final Boolean ok) {
                    resumeClaimOnPlayer(ctx, origin, new Runnable() {
                        @Override
                        public void run() {
                            onClaimWithdrawingDone(ctx, Boolean.TRUE.equals(ok));
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            plugin.getLogger().warning("提交领奖 WAL WITHDRAWING 失败: " + failure.getMessage());
            onClaimDispatchFailure(ctx, failure);
        }
    }

    private void onClaimWithdrawingDone(final ClaimStartContext ctx, final boolean ok) {
        reloadGate.readLock().lock();
        try {
            if (!claimStartContextActive(ctx) || !ok) {
                if (ok) {
                    // 尚未调用 Vault 扣费，回滚是安全的。
                    storage.rollbackClaimAsync(ctx.claimOperationId, null);
                }
                cleanupClaimStart(ctx, true, true);
                sendClaimStartFailed(ctx);
                return;
            }
            int withdrawStatus = VaultHook.WITHDRAW_FAILED;
            try {
                withdrawStatus = VaultHook.withdrawStatus(ctx.player, ctx.cost);
            } catch (Throwable failure) {
                withdrawStatus = VaultHook.WITHDRAW_UNKNOWN;
                plugin.getLogger().warning("扣费异常，保留 WAL 等待恢复: " + failure.getMessage());
            }
            if (withdrawStatus != VaultHook.WITHDRAW_SUCCESS) {
                if (withdrawStatus == VaultHook.WITHDRAW_UNKNOWN) {
                    ctx.charged = true;
                    plugin.getLogger().warning("扣费结果未知，保留未决 WAL 等待恢复确认: op="
                            + ctx.claimOperationId + " 玩家=" + ctx.player.getName() + " 金额=" + ctx.cost);
                } else {
                    storage.rollbackClaimAsync(ctx.claimOperationId, null);
                }
                cleanupClaimStart(ctx, true, true);
                try {
                    if (ctx.player.isOnline()) {
                        plugin.getMessages().send(ctx.player, "general.no-economy");
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:claim-no-economy", t);
                }
                return;
            }
            ctx.charged = true;
            submitClaimPaidAsync(ctx, Thread.currentThread());
        } finally {
            reloadGate.readLock().unlock();
        }
    }

    private void submitClaimPaidAsync(final ClaimStartContext ctx, final Thread origin) {
        try {
            storage.markClaimPaidAsync(ctx.claimOperationId, new Consumer<Boolean>() {
                @Override
                public void accept(final Boolean ok) {
                    resumeClaimOnPlayer(ctx, origin, new Runnable() {
                        @Override
                        public void run() {
                            onClaimPaidDone(ctx, Boolean.TRUE.equals(ok));
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            plugin.getLogger().warning("提交领奖 WAL PAID 失败: " + failure.getMessage());
            onClaimDispatchFailure(ctx, failure);
        }
    }

    private void onClaimPaidDone(final ClaimStartContext ctx, final boolean ok) {
        reloadGate.readLock().lock();
        try {
            if (!ok) {
                // PAID 落盘失败：已扣费时只有退款回执成功才允许回滚，否则保留未决记录待恢复。
                refundFailedPaidClaimStart(ctx);
                cleanupClaimStart(ctx, true, true);
                sendClaimStartFailed(ctx);
                return;
            }
            if (!claimStartContextActive(ctx)) {
                refundAndRollbackChargedStart(ctx);
                cleanupClaimStart(ctx, true, true);
                sendClaimStartFailed(ctx);
                return;
            }
            openSessionAfterAsyncClaimLocked(ctx);
        } finally {
            reloadGate.readLock().unlock();
        }
    }

    private void refundFailedPaidClaimStart(final ClaimStartContext ctx) {
        if (!ctx.charged) {
            // cost<=0 或未扣费：无经济副作用，可安全回滚。
            storage.rollbackClaimAsync(ctx.claimOperationId, null);
            return;
        }
        boolean refunded = false;
        if (VaultHook.isEnabled()) {
            try {
                refunded = VaultHook.deposit(ctx.player, ctx.cost);
            } catch (Throwable refundError) {
                plugin.getLogger().warning("PAID WAL 失败后退款异常: " + refundError.getMessage());
            }
        } else {
            plugin.getLogger().warning("PAID WAL 失败时 Vault 未启用，保留未决记录待恢复: op="
                    + ctx.claimOperationId);
        }
        if (refunded) {
            storage.rollbackClaimAsync(ctx.claimOperationId, null);
        } else {
            plugin.getLogger().warning("PAID WAL 失败且退款未确认成功，保留未决记录待恢复: op="
                    + ctx.claimOperationId + " 玩家=" + ctx.player.getName() + " 金额=" + ctx.cost);
            // 尽力推进到 PAID（若只是瞬间写失败）；否则保持 WITHDRAWING，恢复时同样按已扣费处理。
            try {
                storage.markClaimPaidNow(ctx.claimOperationId);
            } catch (Throwable keepFailure) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:claim-retain", keepFailure);
            }
        }
    }

    private void refundAndRollbackChargedStart(final ClaimStartContext ctx) {
        if (!ctx.charged) {
            storage.rollbackClaimAsync(ctx.claimOperationId, null);
            return;
        }
        boolean refunded = false;
        if (VaultHook.isEnabled()) {
            try {
                refunded = VaultHook.deposit(ctx.player, ctx.cost);
            } catch (Throwable refundError) {
                plugin.getLogger().warning("开箱中止退款异常: " + refundError.getMessage());
            }
        }
        if (refunded) {
            storage.rollbackClaimAsync(ctx.claimOperationId, null);
        } else {
            plugin.getLogger().warning("开箱中止退款未确认成功，保留未决记录待恢复: op="
                    + ctx.claimOperationId + " 玩家=" + ctx.player.getName() + " 金额=" + ctx.cost);
        }
    }

    private boolean claimStartContextActive(final ClaimStartContext ctx) {
        if (!sessions.isStartingGeneration(ctx.playerId, ctx.generation)
                || reloading || ctx.player == null || !ctx.player.isOnline()) {
            return false;
        }
        SearchPoint currentPoint = ctx.initialPoint;
        if (!ctx.initialPoint.isVirtual()) {
            currentPoint = points.get(ctx.initialPoint.key());
            if (currentPoint == null || currentPoint != ctx.initialPoint) {
                return false;
            }
        }
        for (LootTable candidate : ctx.tables) {
            LootTable currentTable = plugin.getLootManager().getTable(candidate.getName());
            if (currentTable != candidate || !candidate.isEnabled()) {
                return false;
            }
        }
        return true;
    }

    private void openSessionAfterAsyncClaimLocked(final ClaimStartContext ctx) {
        SearchSession session = null;
        boolean reservationAttached = false;
        try {
            if (ctx.charged) {
                plugin.getMessages().send(ctx.player, "search.paid", "cost", String.valueOf(ctx.cost));
            }
            session = new SearchSession(plugin, ctx.player, ctx.initialPoint, ctx.table,
                    ctx.result, ctx.cost);
            session.assignClaim(ctx.claimOperationId, ctx.playerId, ctx.initialPoint.key());
            if (ctx.reservationId != null) {
                session.assignReservation(ctx.reservationId, ctx.reservationOwner, ctx.initialPoint.key());
                reservationAttached = true;
            }
            SearchSession previous = sessions.putIfAbsent(ctx.playerId, session);
            if (previous != null) {
                SearchPoint previousPoint = previous.getPoint();
                boolean samePoint = previousPoint != null
                        && ctx.initialPoint.key().equals(previousPoint.key());
                if (!samePoint) {
                    releasePointLock(ctx.initialPoint.key(), ctx.playerId);
                }
                session.endQuietly();
                activeClaimOperations.remove(ctx.claimOperationId);
                sessions.clearStarting(ctx.playerId, ctx.generation);
                plugin.getMessages().send(ctx.player, "search.already-open");
                return;
            }
            session.open();
            sessions.clearStarting(ctx.playerId, ctx.generation);
        } catch (Throwable exception) {
            if (session != null) {
                try {
                    session.endQuietly();
                } finally {
                    removeSession(ctx.player, session);
                    if (!sessions.containsKey(ctx.playerId)) {
                        releasePointLock(ctx.initialPoint.key(), ctx.playerId);
                    }
                }
                if (!reservationAttached && ctx.reservationId != null) {
                    releaseClaimStartReservation(ctx);
                }
            } else {
                sessions.remove(ctx.playerId);
                releasePointLock(ctx.initialPoint.key(), ctx.playerId);
                releaseClaimStartReservation(ctx);
                refundAndRollbackChargedStart(ctx);
            }
            activeClaimOperations.remove(ctx.claimOperationId);
            sessions.clearStarting(ctx.playerId, ctx.generation);
            plugin.getLogger().log(Level.WARNING, "打开搜刮界面失败: " + exception.getMessage(), exception);
            sendClaimStartFailed(ctx);
        }
    }

    private void resumeClaimOnPlayer(final ClaimStartContext ctx, final Thread origin,
                                     final Runnable action) {
        if (Thread.currentThread() == origin) {
            action.run();
            return;
        }
        try {
            Scheduler.TaskHandle handle = Scheduler.runFor(ctx.player, new Runnable() {
                @Override
                public void run() {
                    action.run();
                }
            });
            if (handle == null || !handle.isScheduled()) {
                onClaimDispatchFailure(ctx, new IllegalStateException("目标玩家区域任务未调度（玩家可能已退出）"));
            }
        } catch (Throwable failure) {
            onClaimDispatchFailure(ctx, failure);
        }
    }

    private void onClaimDispatchFailure(final ClaimStartContext ctx, final Throwable failure) {
        plugin.getLogger().warning("开箱 WAL 回调调度失败: "
                + (failure == null ? "未知原因" : failure.getMessage()));
        if (!ctx.charged) {
            try {
                storage.rollbackClaimAsync(ctx.claimOperationId, null);
            } catch (Throwable ignored) {
                // 恢复时 BEGIN 会被安全回滚
            }
        } else {
            // 已扣费但回调无法回到玩家区域：立即退款，只有退款回执成功才回滚，否则保留未决。
            try {
                refundAndRollbackChargedStart(ctx);
            } catch (Throwable refundFailure) {
                plugin.getLogger().warning("开箱回调失败后退款异常，保留未决记录待恢复: op="
                        + ctx.claimOperationId + " 原因=" + refundFailure.getMessage());
            }
        }
        cleanupClaimStart(ctx, true, true);
    }

    private void cleanupClaimStart(final ClaimStartContext ctx, boolean releaseReservation,
                                   boolean releaseLock) {
        if (ctx.claimOperationId != null) {
            activeClaimOperations.remove(ctx.claimOperationId);
        }
        boolean cleared = sessions.clearStarting(ctx.playerId, ctx.generation);
        if (cleared && releaseLock) {
            releasePointLock(ctx.initialPoint.key(), ctx.playerId);
        }
        if (releaseReservation) {
            releaseClaimStartReservation(ctx);
        }
    }

    private void releaseClaimStartReservation(final ClaimStartContext ctx) {
        if (ctx.reservationId == null || ctx.reservationOwner == null) {
            return;
        }
        try {
            storage.releaseReservationAsync(ctx.reservationOwner, ctx.initialPoint.key(),
                    ctx.reservationId);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:claim-release-reservation", t);
        }
    }

    private void sendClaimStartFailed(final ClaimStartContext ctx) {
        try {
            if (ctx.player != null && ctx.player.isOnline()) {
                plugin.getMessages().send(ctx.player, "search.failed");
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:claim-failed", t);
        }
    }

    /** 异步回调切回玩家区域失败（例如玩家已下线且调度器拒绝）时幂等清理锁、占位与 starting 标记（P0-05）。 */
    private void cleanupDispatchFailure(Player player, SearchPoint point, UUID playerId, long generation,
                                        UUID reservationOwner, String reservationKey,
                                        String reservationId, Throwable failure) {
        plugin.getLogger().warning("搜刮异步回调调度失败: "
                + (failure == null ? "未知原因" : failure.getMessage()));
        releaseStartingLease(playerId, generation, point == null ? null : point.key(),
                reservationOwner, reservationKey, reservationId, true);
        try {
            if (player != null && player.isOnline()) {
                plugin.getMessages().send(player, "search.failed");
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:744", t);
            // 玩家已离线
        }
    }

    private void releaseStartingLease(UUID playerId, long generation, String pointKey,
                                      UUID reservationOwner, String reservationKey,
                                      String reservationId, boolean releaseLock) {
        boolean cleared = sessions.clearStarting(playerId, generation);
        if (cleared && releaseLock && pointKey != null) {
            releasePointLock(pointKey, playerId);
        }
        if (reservationId != null && reservationOwner != null && reservationKey != null) {
            try {
                storage.releaseReservationAsync(reservationOwner, reservationKey, reservationId);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:759", t);
                // 占位按 TTL 过期
            }
        }
    }

    /** 清理超时的异步开始租约；迟到回调因世代号不匹配不会影响已释放锁或新会话。 */
    public void cleanupExpiredStarting() {
        for (SessionRegistry.StartingLease lease : sessions.expireStarting(System.currentTimeMillis())) {
            releaseStartingLease(lease.playerId, lease.generation, lease.pointKey,
                    lease.reservationOwner, lease.pointKey, lease.reservationId, true);
        }
    }

    /** 玩家退出/被踢：取消会话并立即释放尚未完成的异步开始占位与点位锁（P0-05）。 */
    public void handlePlayerQuit(Player player) {
        if (player == null) {
            return;
        }
        cancelAutoLink(player.getUniqueId());
        SearchSession session = sessions.get(player.getUniqueId());
        if (session != null) {
            session.endQuietly();
        }
        SessionRegistry.StartingLease lease = sessions.startingLease(player.getUniqueId());
        if (lease != null) {
            releaseStartingLease(lease.playerId, lease.generation, lease.pointKey,
                    lease.reservationOwner, lease.pointKey, lease.reservationId, true);
        }
    }

    /** 处理搜刮界面的点击 */
    public void handleClick(InventoryClickEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (!(holder instanceof SearchHolder)) {
            return;
        }
        SearchSession session = ((SearchHolder) holder).getSession();
        if (session != null) {
            // 复用已经取到的顶层 Holder，避免每次点击重复创建视图包装对象。
            session.handleClick(event, holder);
        }
    }

    /** 处理搜刮界面的关闭 */
    public void handleClose(InventoryCloseEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (!(holder instanceof SearchHolder)) {
            return;
        }
        SearchSession session = ((SearchHolder) holder).getSession();
        if (session != null) {
            session.handleClose(event);
        }
    }

    /** 玩家受伤时调用 */
    public void handleDamage(Player player, double damage) {
        if (player == null) {
            return;
        }
        SearchSession session = sessions.get(player.getUniqueId());
        if (session == null || session.isFinished() || session.isEnded()) {
            return;
        }
        // 一次事件只取一次配置快照，避免连续读两次 volatile settings。
        SettingsSnapshot snapshot = settings;
        if (!snapshot.cancelOnDamage) {
            return;
        }
        if (damage >= snapshot.cancelDamageThreshold) {
            session.onDamage();
        }
    }

    /** 取玩家当前的会话 */
    public SearchSession getSession(Player player) {
        if (player == null) {
            return null;
        }
        return sessions.get(player.getUniqueId());
    }

    /** 只移除指定会话，避免旧会话把玩家新开的会话误删 */
    public void removeSession(Player player, SearchSession expected) {
        if (player == null || expected == null) {
            return;
        }
        UUID playerId = player.getUniqueId();
        synchronized (pointLockMonitor) {
            SearchSession current = sessions.get(playerId);
            if (current != expected) {
                return;
            }
            SearchPoint point = current.getPoint();
            if (point != null) {
                pointLocks.releaseLocked(point.key(), playerId);
            }
            // 点位锁与会话一起在同一把监视器内移除；startSearchInternal 的取锁也走同一把锁，
            // 因此不会再出现“旧会话删掉新会话点位锁”的窗口。
            sessions.removeIfSame(playerId, expected);
            String operationId = expected.getClaimOperationId();
            if (operationId != null) {
                activeClaimOperations.remove(operationId);
            }
        }
    }

    /** 插件关闭时清理全部会话 */
    public void shutdown() {
        if (Compat.isFolia()) {
            // Folia 全局线程不能直接改玩家背包/经验条/界面；逐玩家回到区域线程结束，
            // 并等待清理完成，避免关服时留下半结算的会话。
            try {
                endAllSessions("search.cancelled");
            } catch (Throwable failure) {
                // 关服阶段单个会话/区域异常不能阻断后续存储关闭，但必须留下原因。
                plugin.getLogger().warning("关闭 Folia 搜刮会话失败: " + safeMessage(failure));
            }
        } else {
            for (SearchSession session : sessions.snapshotList()) {
                try {
                    session.endQuietly();
                } catch (Throwable failure) {
                    plugin.getLogger().warning("关闭搜刮会话失败（"
                            + playerName(session) + "）: " + safeMessage(failure));
                }
            }
        }
        sessions.clear();
        pointLocks.clear();
        fallbackClear();
    }

    /**
     * 插件重载前结束全部搜刮会话，避免旧点位/旧表对象被清空后界面悬空。
     *
     * @return 是否确认所有会话都已结束；Folia 下返回值可能为 false（玩家区域线程卡住/已销毁），
     * 调用方应放弃重载，避免旧会话在重载后继续写旧点位冷却。
     */
    public boolean endAllSessions(String messagePath) {
        List<SearchSession> snapshot = sessions.snapshotList();
        if (snapshot.isEmpty()) {
            return true;
        }
        if (Compat.isFolia()) {
            // Folia 的全局线程不能直接 closeInventory/改经验条；逐玩家回到区域线程。
            // 不立即 clear：cancel 在各自区域线程里 removeSession 并释放点位锁，
            // 否则旧界面还没关掉就把 map 清空，可能让同一玩家同时开出第二个会话。
            final CountDownLatch done = new CountDownLatch(snapshot.size());
            for (final SearchSession session : snapshot) {
                final Player player = session.getPlayer();
                if (player == null || !player.isOnline()) {
                    try {
                        session.endQuietly();
                    } catch (Throwable failure) {
                        plugin.getLogger().warning("结束离线搜刮会话失败（"
                                + playerName(session) + "）: " + safeMessage(failure));
                    } finally {
                        done.countDown();
                    }
                    continue;
                }
                try {
                    if (Scheduler.isOwnedByCurrentRegion(player)) {
                        // 玩家命令/事件通常就在自己的区域线程执行；此时再排队会等到下一 tick，
                        // 而当前线程正等待 latch，会自锁到 10 秒超时。直接在本线程结束即可。
                        try {
                            session.cancel(messagePath);
                        } catch (Throwable failure) {
                            plugin.getLogger().warning("结束搜刮会话失败（"
                                    + playerName(session) + "）: " + safeMessage(failure));
                        } finally {
                            done.countDown();
                        }
                        continue;
                    }
                    Scheduler.TaskHandle handle = Scheduler.runFor(player, new Runnable() {
                        @Override
                        public void run() {
                            try {
                                session.cancel(messagePath);
                            } catch (Throwable failure) {
                                plugin.getLogger().warning("结束搜刮会话失败（"
                                        + playerName(session) + "）: " + safeMessage(failure));
                            } finally {
                                done.countDown();
                            }
                        }
                    });
                    if (handle == null || !handle.isScheduled()) {
                        // 玩家区域已销毁：任务不会执行，不能一直等到超时才发现。
                        done.countDown();
                    }
                } catch (Throwable failure) {
                    plugin.getLogger().warning("调度搜刮会话结束任务失败（"
                            + playerName(session) + "）: " + safeMessage(failure));
                    done.countDown();
                }
            }
            // 全局 tick 线程不能等待玩家区域任务：玩家若位于全局区域，
            // EntityScheduler 会把任务排到当前线程，latch 永远等不到，最终触发看门狗。
            // 这里只投递关闭任务并立即返回，由调用方放弃本次重载，玩家界面会在下一 tick 关闭。
            if (Scheduler.isGlobalTickThread()) {
                if (!sessions.isEmpty()) {
                    plugin.getLogger().warning("Folia 全局线程不等待搜刮会话结束，已投递关闭任务并放弃本次重载。");
                }
                return sessions.isEmpty();
            }
            try {
                if (!done.await(10L, TimeUnit.SECONDS)) {
                    plugin.getLogger().warning("等待 Folia 搜刮会话结束超时，已放弃本次重载。");
                }
            } catch (InterruptedException interrupted) {
                // 共享线程不能保留中断标记：清除后明确放弃本次等待，
                // 由 sessions.isEmpty() 判断是否允许继续重载。
                Thread.interrupted();
                plugin.getLogger().warning("等待 Folia 搜刮会话结束被中断，已清理中断标记并放弃本次重载。");
            }
            // 只有 map 真的空了才允许继续重载；旧会话不能再触碰新加载的点位。
            return sessions.isEmpty();
        }
        for (SearchSession session : snapshot) {
            try {
                session.cancel(messagePath);
            } catch (Throwable failure) {
                // 最后以 sessions 是否真的清空为准，不能强行清表后带病重载。
                plugin.getLogger().warning("结束搜刮会话失败（"
                        + playerName(session) + "）: " + safeMessage(failure));
            }
        }
        return sessions.isEmpty();
    }

    /** 当前正在搜刮的人数 */
    public int activeSessions() {
        return sessions.size();
    }


    /**
     * 指定表是否有进行中的会话。
     * <p>
     * 删除表文件前必须检查：会话已经抽完奖并持有旧 LootTable 对象，
     * 删除后 markLooted() 找不到表会跳过冷却，active 点位也会被 unlink；
     * 这会让管理员在有人搜刮时误删表，产生“奖励已发但冷却丢失”的窗口。
     * 多表点位按包含关系检查，副表也不能在会话进行中删除。
     */
    private static String playerName(SearchSession session) {
        try {
            return session != null && session.getPlayer() != null
                    ? session.getPlayer().getName() : "已离线玩家";
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManager.java:1007", t);
            return "未知玩家";
        }
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty()
                ? failure.getClass().getSimpleName() : message;
    }


    /**
     * 关服等待异步写盘超时后，把待写点位数据同步导出到 points-recovery.yml，供下次启动恢复。
     * 返回应急文件；失败返回 null。
     */
    public File dumpEmergencyPoints() {
        return persistence.dumpEmergency();
    }
}
