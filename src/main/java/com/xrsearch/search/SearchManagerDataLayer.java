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
import java.util.concurrent.locks.ReentrantReadWriteLock;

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
abstract class SearchManagerDataLayer {

    protected XrSearchContext plugin;
    protected Storage storage;
    /** /xrs reload 会整体替换 Settings 快照；volatile 保证区域线程看到新引用 */
    protected volatile SettingsSnapshot settings;
    protected File file;
    // 状态容器独立成类：点位/虚拟表、兜底冷却、会话表、点位锁各自有清晰边界，
    // SearchManager 只保留门面与业务编排。容器本身仍是并发的（Folia 区域线程）。
    protected PointRepository points = new PointRepository();
    protected FallbackCooldownStore fallback = new FallbackCooldownStore();
    protected SessionRegistry sessions = new SessionRegistry();
    protected PointLockRegistry pointLocks = new PointLockRegistry();
    protected SearchPersistence persistence;
    /**
     * 点位锁与“会话入表/离表”必须作为一个整体更新。
     * 旧实现先 remove(session) 再 remove(pointLock)，两者之间的窗口里同一玩家重新开箱，
     * 旧会话的收尾可能把新会话刚拿到的锁删掉；Folia 多区域线程下这会变成偶发双开会话。
     */
    protected Object pointLockMonitor = new Object();
    /**
     * P1-01 人工对账队列：WITHDRAWING 崩溃后无法从余额/回执确认经济状态的记录。
     * 队列由 WAL 派生，只保存 operationId 到记录的快照，不会自行退款；
     * 必须由管理员通过 /xrs claims refund|writeoff 显式处理。
     */
    private final java.util.Map<String, com.xrsearch.storage.ClaimJournal.ClaimRecord> reconciliationQueue =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, com.xrsearch.storage.ClaimJournal.ClaimRecord>());
    /**
     * P0-01 per-operation 对账互斥标记：管理员命令（/xrs claims refund|writeoff，异步线程池）
     * 与启动恢复线程共用同一抢占集合。只有成功 add 的线程可以读取/推进该记录并调用 Vault；
     * 并发重复调用立即失败返回，从根本上消除“两个线程都读到 WITHDRAWING/PAID 各自退款”。
     */
    private final Set<String> reconciliationInFlight = ConcurrentHashMap.newKeySet();
    /** 全局冷却（含虚拟点）使用的固定 UUID */
    public static final UUID GLOBAL_UUID = new UUID(0L, 0L);
    /**
     * CE/IA 自动绑定会为每个方块生成虚拟键；没有上限时长期运行会把
     * points.yml 写爆、内存也被历史方块占满。达到上限后只停止新增映射，
     * 实际冷却仍按存储键生效（不会放行重复搜刮），只是 /xrs reset 无法枚举这些孤儿键。
     */
    protected static final int MAX_VIRTUAL_TABLES = 20000;
    /** 单次 /xrs auto 的硬上限：避免超平坦/容器密集地图一次写入数万点位并卡住区域线程。 */
    protected static final int MAX_AUTO_LINK_POINTS = 4096;
    /**
     * 单次自动绑定的方块检查上限。半径 32 时理论范围约 27.4 万格，
     * 空地图全扫一遍会长时间占用区域线程；达到上限就停止，提示管理员缩小半径。
     */
    protected static final int MAX_AUTO_LINK_SCAN = 65536;
    protected volatile boolean virtualLimitWarned = false;
    /** /xrs reload 期间拒绝新会话，避免区域线程读到替换中的点位/表对象 */
    protected volatile boolean reloading = false;
    /**
     * 正在由在线会话/开箱流程持有的 operationId。启动恢复线程会定时重试未决记录，
     * 必须跳过仍活跃的操作，避免把在线玩家已扣费/正在揭示的记录当崩溃残留退款。
     */
    protected final Set<String> activeClaimOperations = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * 重载闸门：startSearch 持读锁，beginReload 短暂拿写锁排空读者。
     * 真正的配置替换发生在 reloading=true 且没有读者的阶段，因此不会被旧会话
     * 持有的旧表对象干扰；写锁不会跨越 endAllSessions 的跨线程等待。
     */
    protected ReentrantReadWriteLock reloadGate =
            new ReentrantReadWriteLock();

    /** 双箱子水平相邻方向；常量数组避免每次右键都新建临时二维数组。 */
    protected static final int[][] CHEST_NEIGHBOR_OFFSETS = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1}
    };


    /** /xrs reload 切换到新的配置快照；旧会话仍持有它们自己的 Settings */
    public void setSettings(SettingsSnapshot settings) {
        if (settings != null) {
            this.settings = settings;
        }
    }

    /**
     * 标记正在重载；期间新的搜刮请求直接返回，避免读到半新半旧的配置。
     * <p>
     * 这里采用“两阶段”而不是一直持有写锁：先置 reloading，再短暂拿写锁把
     * 已经在临界区里的 startSearch 排空，随后立即释放。若一直持写锁去等待
     * Folia 区域线程取消会话，而该区域线程正好阻塞在 readLock 上，就会互相等待。
     * 释放写锁后 reloading 仍为 true，新请求会在拿读锁前就被拒绝，不会读配置。
     */
    public void beginReload() {
        reloading = true;
        reloadGate.writeLock().lock();
        reloadGate.writeLock().unlock();
    }

    public void endReload() {
        reloading = false;
    }

    /** 加载 points.yml；真正的文件解析与快照替换由 SearchPersistence 负责。 */
    public void load() {
        persistence.load();
        // P0-02：这里不再隐式恢复 WAL。真实服务器必须等 VaultHook.init() 完成后，
        // 由 XrSearch 专用恢复线程调用 recoverPendingClaims()，避免把“Vault 未加载”误判为已退款。
    }

    /**
     * P0-03/P0-02 崩溃恢复：消费 ClaimJournal 中所有未决记录。
     * <ul>
     *   <li>BEGIN：尚未进入扣费，直接回滚；</li>
     *   <li>WITHDRAWING：已进入/可能已进入扣费，必须按“可能已扣费”保守处理：仅在 Vault
     *       已初始化且退款回执为 true 后回滚，否则保持未决等待重试；</li>
     *   <li>PAID：已扣费但首件奖励未可见，同样必须确认 Vault 可用且退款回执成功；</li>
     *   <li>AWARDED：奖励已可见但冷却未提交，幂等补写冷却/一次性点位标记后提交，不重复发奖。</li>
     * </ul>
     * Vault 未加载/未启用、退款 false 或抛异常时绝不删除未决记录。返回本次成功处理的记录数，
     * 失败记录保留为未决状态供启动重试循环再次处理。
     */
public int recoverPendingClaims() {
        java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        if (pending == null || pending.isEmpty()) {
            pruneReconciliationQueue();
            return 0;
        }
        int recovered = 0;
        boolean pointsChanged = false;
        for (com.xrsearch.storage.ClaimJournal.ClaimRecord listed : pending) {
            final String listedOp = listed.operationId;
            if (activeClaimOperations.contains(listedOp)) {
                continue;
            }
            /*
             * P0-01：恢复线程与 /xrs claims refund|writeoff 必须共用同一 per-operation 原子抢占标记。
             * 抢不到说明管理员或其它恢复流程正在推进该记录，本次直接跳过，绝不并发退款。
             */
            if (!reconciliationInFlight.add(listedOp)) {
                continue;
            }
            try {
                // 抢占成功后重读 WAL 最新状态：列表快照可能已被管理员推进到 REFUNDING/REFUNDED。
                com.xrsearch.storage.ClaimJournal.ClaimRecord record = findLatestClaimRecord(listedOp);
                if (record == null || activeClaimOperations.contains(record.operationId)) {
                    continue;
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUNDING
                        || record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
                    /*
                     * P0-01（r8/r9 fail-closed）：REFUNDING/REFUND_RETRYING 都代表“退款已发起、结果未知”。
                     * 只能使用 provider 按 operationId 可验证的回执；REFUND_RETRYING 的唯一一次重试已经
                     * 持久化消费，恢复绝不再调用 deposit，只允许 provider TRUE 或 confirm-credited 补终态，
                     * 无回执时保留未决并在恢复结束后重建人工对账队列。
                     */
                    if (finalizeRefunding(record, record.balanceBeforeRefund, true, "recovery")) {
                        recovered++;
                    } else {
                        retainForReconciliation(record,
                                record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING
                                        ? "REFUND_RETRYING 人工重试已消费且无 provider 回执，fail-closed 保持未决"
                                        : "REFUNDING 结果未知且无 provider 回执，fail-closed 保持未决");
                    }
                    continue;
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.BEGIN) {
                    if (storage.rollbackClaimNow(record.operationId)) {
                        recovered++;
                        reconciliationQueue.remove(record.operationId);
                    }
                    continue;
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.WITHDRAWING) {
                    /*
                     * P1-01（r9 fail-closed）：WITHDRAWING 只代表“即将/正在扣费”，不是扣费回执。
                     * 共享余额永远不是单笔 operationId 的证据：真实扣费 12.5 后再来一笔 12.5 外部
                     * 入账，余额会恰好回到扣费前快照，凭余额相等自动回滚会让玩家既无奖励也无退款。
                     * 因此只在两类明确证据下自动处理：
                     *   1) provider 按 operationId 幂等回执明确回答“未扣费”（FALSE） -> 回滚，不退款；
                     *   2) 零成本（无经济副作用） -> 回滚。
                     * 无 provider 回执（null）一律保持 WITHDRAWING 进入人工队列，不读取共享余额；
                     * provider TRUE 才进入确认退款路径；管理员确认未扣费才可 writeoff，确认已扣费才退款。
                     */
                    if (record.cost <= 0.0D) {
                        if (storage.rollbackClaimNow(record.operationId)) {
                            recovered++;
                        }
                        continue;
                    }
                    Boolean receipt = com.xrsearch.hook.VaultHook.verifyDebited(record.operationId);
                    if (receipt != null && !receipt.booleanValue()) {
                        if (storage.rollbackClaimNow(record.operationId)) {
                            recovered++;
                            reconciliationQueue.remove(record.operationId);
                            plugin.getLogger().info("恢复领奖 WAL：provider 回执确认未扣费，回滚不退款: op="
                                    + record.operationId + " 玩家=" + record.owner);
                        }
                        continue;
                    }
                    if (receipt == null) {
                        retainForReconciliation(record,
                                "无 provider 按 operationId 可验证扣费回执，禁止凭共享余额相等/差值推断未扣费或已扣费");
                        continue;
                    }
                    // provider 明确确认已扣费：落到下方“确认退款”路径。
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.WITHDRAWING
                        || record.state == com.xrsearch.storage.ClaimJournal.State.PAID) {
                    // 走到这里的只有两类：PAID（本次扣费的同步成功回执），
                    // 或 provider 回执确认已扣费的 WITHDRAWING。
                    if (record.cost <= 0.0D) {
                        // 零成本记录没有经济副作用，直接回滚，不需要 Vault。
                        if (storage.rollbackClaimNow(record.operationId)) {
                            recovered++;
                        }
                        continue;
                    }
                    if (!com.xrsearch.hook.VaultHook.isEnabled()) {
                        // Vault 未就绪时保持原状态（PAID/WITHDRAWING），不写 REFUNDING，等下次恢复重试。
                        plugin.getLogger().warning("恢复领奖 WAL 退款等待 Vault 启用，保留未决: op="
                                + record.operationId + " 状态=" + record.state);
                        continue;
                    }
                    /*
                     * P0-01：先持久化 REFUNDING 意图（带退款前余额快照）取得唯一退款权，
                     * 再调用 Vault.deposit，成功后写 REFUNDED 终态；中途崩溃/写失败后保持 REFUNDING，
                     * 由 provider 回执或显式人工核对决定补写终态或确认未退后重试（默认 fail-closed）。
                     */
                    double balanceBeforeRefund = com.xrsearch.hook.VaultHook.balanceOrNaN(record.owner);
                    if (startRefund(record, balanceBeforeRefund, "recovery")) {
                        recovered++;
                    }
                    continue;
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.AWARDED) {
                    SearchPoint point = points.get(record.pointKey);
                    String tableSpec = point != null && point.getTable() != null
                            ? point.getTable()
                            : points.virtualGet(record.pointKey);
                    LootTable table = null;
                    if (tableSpec != null && !tableSpec.trim().isEmpty()) {
                        String primary = tableSpec.indexOf(',') >= 0
                                ? tableSpec.substring(0, tableSpec.indexOf(',')).trim() : tableSpec.trim();
                        table = plugin.getLootManager().getTable(primary);
                    }
                    boolean global = table != null && table.isGlobal();
                    java.util.UUID cooldownOwner = global ? GLOBAL_UUID : record.owner;
                    long lootTime = record.lootTime > 0L ? record.lootTime : System.currentTimeMillis();
                    if (global && point != null && !point.isVirtual() && table != null) {
                        if (table.getResetMillis() < 0) {
                            point.setGlobalResetAt(Long.MAX_VALUE);
                        } else if (table.getResetMillis() > 0) {
                            long next = addClamped(lootTime, table.getResetMillis());
                            if (table.isRoundDown()) {
                                next = roundUpClamped(lootTime, table.getResetMillis());
                            }
                            point.setGlobalResetAt(next);
                        }
                        pointsChanged = true;
                    }
                    if (!storage.setLastLoot(cooldownOwner, record.pointKey, lootTime)) {
                        plugin.getLogger().warning("恢复领奖 WAL 补写冷却失败，保留待重试: op="
                                + record.operationId);
                        continue;
                    }
                    if (storage.commitClaimNow(record.operationId, lootTime)) {
                        recovered++;
                        plugin.getLogger().info("已恢复未提交领奖并补写冷却: op=" + record.operationId
                                + " 点位=" + record.pointKey);
                    }
                }
            } catch (Throwable failure) {
                plugin.getLogger().warning("处理未决领奖 WAL 异常: op=" + listedOp
                        + " 原因=" + failure.getMessage());
            } finally {
                reconciliationInFlight.remove(listedOp);
            }
        }
        if (pointsChanged) {
            try {
                persistence.save();
            } catch (Throwable saveFailure) {
                plugin.getLogger().warning("恢复领奖后调度点位保存失败，保留脏标记待重试: "
                        + saveFailure.getMessage());
            }
        }
        rebuildReconciliationQueue();
        return recovered;
    }

    /** 把无法自动判定的记录放入人工对账队列（只记录，不动钱包）。 */
    private void retainForReconciliation(com.xrsearch.storage.ClaimJournal.ClaimRecord record,
                                         String reason) {
        boolean added = !reconciliationQueue.containsKey(record.operationId);
        reconciliationQueue.put(record.operationId, record);
        if (added) {
            String hint;
            if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
                hint = "；人工重试已消费（REFUND_RETRYING），禁止再次 confirm-not-credited 或自动 deposit；"
                        + "请核对到账后仅执行 /xrs claims confirm-credited " + record.operationId
                        + " 补终态（或等待 provider 回执）";
            } else if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUNDING) {
                hint = "；请核对 provider 回执或人工确认资金归属后执行 /xrs claims confirm-credited "
                        + record.operationId + "（仅补终态）或 /xrs claims confirm-not-credited "
                        + record.operationId + "（确认未退后才原子消费唯一一次重试）";
            } else {
                hint = "；确认经济结果后执行 /xrs claims refund " + record.operationId
                        + " 或 /xrs claims writeoff " + record.operationId;
            }
            plugin.getLogger().warning("领奖 WAL 进入人工对账队列: op=" + record.operationId
                    + " 状态=" + record.state
                    + " 玩家=" + record.owner + " 点位=" + record.pointKey
                    + " 金额=" + record.cost + " 扣费前余额=" + record.balanceBefore
                    + " 退款前余额=" + record.balanceBeforeRefund
                    + " 原因=" + reason + hint);
        }
    }

    /**
     * P1-02：以 WAL 最新记录重建人工对账队列（启动恢复结束后调用）。
     * 覆盖 NaN 快照、Vault 未就绪、余额不匹配、WAL 写失败等所有仍停留在
     * WITHDRAWING/PAID/REFUNDING/REFUND_RETRYING 的未决记录；活动会话由 activeClaimOperations 排除。
     */
    private void rebuildReconciliationQueue() {
        java.util.Set<String> live = new java.util.HashSet<String>();
        java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        if (pending != null) {
            for (com.xrsearch.storage.ClaimJournal.ClaimRecord record : pending) {
                if (activeClaimOperations.contains(record.operationId)) {
                    continue;
                }
                if (record.state == com.xrsearch.storage.ClaimJournal.State.WITHDRAWING
                        || record.state == com.xrsearch.storage.ClaimJournal.State.PAID
                        || record.state == com.xrsearch.storage.ClaimJournal.State.REFUNDING
                        || record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
                    live.add(record.operationId);
                    reconciliationQueue.put(record.operationId, record);
                }
            }
        }
        java.util.List<String> stale = new java.util.ArrayList<String>();
        synchronized (reconciliationQueue) {
            for (String op : reconciliationQueue.keySet()) {
                if (!live.contains(op)) {
                    stale.add(op);
                }
            }
        }
        for (String op : stale) {
            reconciliationQueue.remove(op);
        }
    }

    /** 清掉已经不在 WAL 里的对账项（例如被管理员处理或被其它路径回滚）。 */
    private void pruneReconciliationQueue() {
        if (reconciliationQueue.isEmpty()) {
            return;
        }
        java.util.Set<String> live = new java.util.HashSet<String>();
        java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        if (pending != null) {
            for (com.xrsearch.storage.ClaimJournal.ClaimRecord record : pending) {
                live.add(record.operationId);
            }
        }
        java.util.List<String> stale = new java.util.ArrayList<String>();
        synchronized (reconciliationQueue) {
            for (String op : reconciliationQueue.keySet()) {
                if (!live.contains(op)) {
                    stale.add(op);
                }
            }
        }
        for (String op : stale) {
            reconciliationQueue.remove(op);
        }
    }

    /** 当前等待人工对账的领奖记录（只读快照，按进入队列顺序）。 */
    public java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pendingReconciliations() {
        synchronized (reconciliationQueue) {
            return new java.util.ArrayList<com.xrsearch.storage.ClaimJournal.ClaimRecord>(
                    reconciliationQueue.values());
        }
    }

    /** 指定 operationId 是否仍在人工对账队列里。 */
    public boolean isPendingReconciliation(String operationId) {
        return operationId != null && reconciliationQueue.containsKey(operationId);
    }

/**
     * 管理员显式处理一条无法自动判定的领奖 WAL 记录。P0-01 起由持久化状态机驱动：
     * <ul>
     *   <li>WITHDRAWING/PAID + refund=true：先持久化 REFUNDING（带退款前余额快照）取得唯一退款权，
     *       再调用 Vault.deposit，成功后写 REFUNDED 终态；任何一步失败都保持 REFUNDING 可安全重试；</li>
     *   <li>WITHDRAWING/PAID + refund=false：核销只回滚 WAL，不触碰钱包；</li>
     *   <li>REFUNDING：只接受 refund=true，且只按 provider 回执/余额快照核对：确认已到账则补写终态，
     *       明确未退款才原子转为 REFUND_RETRYING 后重试一次 deposit，无法确认时保持未决；核销被拒绝；</li>
     *   <li>REFUND_RETRYING：唯一一次重试已持久化消费，只接受 provider TRUE/confirm-credited 补终态，
     *       任何恢复/重复确认都不再调用 deposit；</li>
     *   <li>同一 operationId 的所有入口（管理员命令 / 恢复线程）共用 per-operation 原子抢占标记，
     *       并发调用不会重复退款。</li>
     * </ul>
     *
     * @param operationId 领奖 operationId
     * @param refund      true=确认已扣费并退款一次；false=核销（确认未扣费，只回滚 WAL）
     * @param actor       操作人（写入日志，便于对账审计）
     * @return true 表示已处理完成（退款成功且 REFUNDED 终态落盘，或核销成功）；false 表示条件不满足
     *         或需要重试，记录保持未决（REFUNDING 时绝不会已被重复加款），可安全重试
     */
    public boolean resolveReconciliation(String operationId, boolean refund, String actor) {
        if (ServerThreads.isServerThread()) {
            // P2-01：同步对账入口会写 WAL/审计并调用 Vault，绝不能在服务器主线程或 Folia 区域线程执行。
            return false;
        }
        if (operationId == null || operationId.trim().isEmpty()) {
            return false;
        }
        // P0-01：所有对账入口共用一个 per-operation 原子抢占标记；抢不到的线程立即失败返回，
        // 不会并发读到同一 WITHDRAWING/PAID 记录后各自调用 Vault.deposit。
        if (!reconciliationInFlight.add(operationId)) {
            plugin.getLogger().warning("人工对账被拒绝：同一 operationId 正在处理中: op=" + operationId
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return false;
        }
        try {
            return resolveReconciliationClaimed(operationId, refund, actor);
        } finally {
            reconciliationInFlight.remove(operationId);
        }
    }

    /** 已取得 per-operation 抢占标记后的对账主逻辑。 */
    private boolean resolveReconciliationClaimed(String operationId, boolean refund, String actor) {
        // 始终以 WAL 最新记录为准：对账队列里可能保存着状态推进前的旧快照。
        com.xrsearch.storage.ClaimJournal.ClaimRecord record = findLatestClaimRecord(operationId);
        if (record == null) {
            reconciliationQueue.remove(operationId);
            return false;
        }
        if (activeClaimOperations.contains(record.operationId)) {
            return false;
        }
        if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUNDING
                || record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
            if (!refund) {
                plugin.getLogger().warning("人工对账核销被拒绝：记录已处于退款链"
                        + "（REFUNDING/REFUND_RETRYING），只能等待退款结果核对后写入 REFUNDED 终态: op="
                        + operationId + " 状态=" + record.state
                        + " 操作人=" + (actor == null ? "未知" : actor));
                return false;
            }
            return finalizeRefunding(record, record.balanceBeforeRefund, false, actor);
        }
        if (record.state != com.xrsearch.storage.ClaimJournal.State.WITHDRAWING
                && record.state != com.xrsearch.storage.ClaimJournal.State.PAID) {
            return false;
        }
        if (!refund) {
            if (!storage.rollbackClaimNow(record.operationId)) {
                plugin.getLogger().warning("人工对账写回滚 WAL 失败，请人工核对: op=" + operationId);
                return false;
            }
            reconciliationQueue.remove(record.operationId);
            plugin.getLogger().info("人工对账已处理领奖 WAL: op=" + operationId
                    + " 决定=核销不退款"
                    + " 金额=" + record.cost + " 玩家=" + record.owner
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return true;
        }
        if (!com.xrsearch.hook.VaultHook.isEnabled()) {
            plugin.getLogger().warning("人工对账退款被拒绝：Vault 未启用，记录保持未决: op=" + operationId);
            return false;
        }
        double balanceBeforeRefund = com.xrsearch.hook.VaultHook.balanceOrNaN(record.owner);
        return startRefund(record, balanceBeforeRefund, actor);
    }

    /** 按 operationId 读取 WAL 中的最新未决记录；不存在（已终态/已回滚）返回 null。 */
    private com.xrsearch.storage.ClaimJournal.ClaimRecord findLatestClaimRecord(String operationId) {
        java.util.List<com.xrsearch.storage.ClaimJournal.ClaimRecord> pending = storage.pendingClaims();
        if (pending != null) {
            for (com.xrsearch.storage.ClaimJournal.ClaimRecord candidate : pending) {
                if (operationId.equals(candidate.operationId)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    /**
     * P0-01：取得唯一退款权并执行退款。调用前必须已持有 reconciliationInFlight 抢占标记；
     * 先同步落盘 REFUNDING 意图（带退款前余额快照），写盘失败或被其它流程抢先推进时
     * 绝不调用 Vault.deposit。
     */
    private boolean startRefund(com.xrsearch.storage.ClaimJournal.ClaimRecord record,
                                double balanceBeforeRefund, String actor) {
        if (!storage.markClaimRefundingNow(record.operationId, balanceBeforeRefund)) {
            plugin.getLogger().warning("持久化 REFUNDING 意图失败，未调用 Vault 退款: op="
                    + record.operationId + " 状态=" + record.state + " 操作人="
                    + (actor == null ? "未知" : actor));
            return false;
        }
        // 入队/更新为 WAL 最新 REFUNDING 记录（含真实持久化的 balanceBeforeRefund 快照）。
        com.xrsearch.storage.ClaimJournal.ClaimRecord persisted = findLatestClaimRecord(record.operationId);
        com.xrsearch.storage.ClaimJournal.ClaimRecord queued = persisted != null ? persisted : record;
        reconciliationQueue.put(record.operationId, queued);
        return attemptDepositAndFinalize(queued, balanceBeforeRefund, actor);
    }

    /**
     * 持有持久化 REFUNDING 意图的线程执行唯一一次 deposit。deposit 返回明确成功才尝试写
     * REFUNDED 终态；失败/未知/终态写失败都保留 REFUNDING，不再凭共享余额猜测补写或重试。
     */
    private boolean attemptDepositAndFinalize(com.xrsearch.storage.ClaimJournal.ClaimRecord record,
                                              double balanceBeforeRefund, String actor) {
        int status;
        try {
            status = com.xrsearch.hook.VaultHook.depositStatus(record.owner, record.cost);
        } catch (Throwable failure) {
            status = com.xrsearch.hook.VaultHook.DEPOSIT_UNKNOWN;
        }
        if (status != com.xrsearch.hook.VaultHook.DEPOSIT_SUCCESS) {
            refreshQueuedRecord(record.operationId);
            plugin.getLogger().warning("退款未确认成功或结果未知，记录保持持久化未决状态（fail-closed，"
                    + "不凭余额再次加款或写终态；等待 provider 回执或管理员人工核对）: op="
                    + record.operationId + " state=" + record.state + " status=" + status + " 操作人="
                    + (actor == null ? "未知" : actor));
            return false;
        }
        if (!storage.markClaimRefundedNow(record.operationId)) {
            refreshQueuedRecord(record.operationId);
            plugin.getLogger().warning("退款调用返回成功但写入 REFUNDED 终态失败，记录保持原未决状态（"
                    + record.state + "）；不得再次调用 deposit，需人工/回执核对后用 confirm-credited 补终态: op="
                    + record.operationId);
            return false;
        }
        reconciliationQueue.remove(record.operationId);
        plugin.getLogger().info("退款成功并写入 REFUNDED 终态: op=" + record.operationId
                + " 金额=" + record.cost + " 玩家=" + record.owner
                + " 操作人=" + (actor == null ? "未知" : actor));
        return true;
    }

    /** 用 WAL 最新记录刷新对账队列条目，保证状态与退款前余额快照是最新值。 */
    private void refreshQueuedRecord(String operationId) {
        com.xrsearch.storage.ClaimJournal.ClaimRecord latest = findLatestClaimRecord(operationId);
        if (latest == null) {
            reconciliationQueue.remove(operationId);
            return;
        }
        if (latest.state == com.xrsearch.storage.ClaimJournal.State.REFUNDING
                || latest.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING
                || latest.state == com.xrsearch.storage.ClaimJournal.State.WITHDRAWING
                || latest.state == com.xrsearch.storage.ClaimJournal.State.PAID) {
            reconciliationQueue.put(operationId, latest);
        } else {
            reconciliationQueue.remove(operationId);
        }
    }

    /**
     * 根据可信证据或显式人工核对确认资金已到账：仅补写 REFUNDED 终态，绝不调用 deposit。
     */
    private boolean confirmRefunded(com.xrsearch.storage.ClaimJournal.ClaimRecord record,
                                    boolean recovery, String actor) {
        final String op = record.operationId;
        if (storage.markClaimRefundedNow(op)) {
            reconciliationQueue.remove(op);
            plugin.getLogger().info((recovery
                    ? "恢复领奖 WAL：provider 退款回执确认已到账并补写 REFUNDED 终态: op="
                    : "人工核对：确认退款已到账并补写 REFUNDED 终态（不再加款）: op=") + op
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return true;
        }
        refreshQueuedRecord(op);
        plugin.getLogger().warning("核对确认已退款但写入 REFUNDED 终态失败，保持原未决状态等待人工/回执重试: op="
                + op + " 状态=" + record.state);
        return false;
    }

    /**
     * P0-01（r8/r9 fail-closed）：处理已持久化 REFUNDING/REFUND_RETRYING 的记录（管理员重试或启动恢复共用）。
     * <ol>
     *   <li>REFUND_RETRYING：唯一一次重试已持久化消费，绝不再调用 deposit；provider TRUE 只补终态，
     *       无回执或 FALSE 一律保持未决等待可信回执/confirm-credited；</li>
     *   <li>REFUNDING：仅当 provider 按 operationId 提供可验证回执时据此决策：TRUE 只补终态；
     *       FALSE 必须先原子落盘 REFUNDING→REFUND_RETRYING 消费唯一重试权，成功后才可调用一次 deposit；</li>
     *   <li>无 provider 回执时禁止用共享余额推断单笔退款：不因余额等于“退款前”再次加款，
     *       也不因余额等于“退款前 + 金额”自动写终态；保持未决并要求显式人工核对或回执。</li>
     * </ol>
     */
    private boolean finalizeRefunding(com.xrsearch.storage.ClaimJournal.ClaimRecord record,
                                      double balanceBeforeRefund, boolean recovery, String actor) {
        final String op = record.operationId;
        Boolean receipt = com.xrsearch.hook.VaultHook.verifyRefunded(op);
        if (receipt == null) {
            refreshQueuedRecord(op);
            plugin.getLogger().warning(record.state + " 无 provider 按 operationId 可验证回执，fail-closed 保持未决："
                    + "不按余额自动加款或写终态，"
                    + (record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING
                            ? "人工重试已消费，仅可用 /xrs claims confirm-credited " + op + " 补终态（操作人="
                            : "需 /xrs claims confirm-credited " + op
                            + " 或 /xrs claims confirm-not-credited " + op + " 人工核对（操作人=")
                    + (actor == null ? "未知" : actor) + "）");
            return false;
        }
        if (receipt.booleanValue()) {
            return confirmRefunded(record, recovery, actor);
        }
        if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
            refreshQueuedRecord(op);
            plugin.getLogger().warning("REFUND_RETRYING 人工重试已持久化消费，provider 回执为未退款也不得再次 deposit: op="
                    + op + " 操作人=" + (actor == null ? "未知" : actor));
            return false;
        }
        if (!com.xrsearch.hook.VaultHook.isEnabled()) {
            refreshQueuedRecord(op);
            plugin.getLogger().warning("REFUNDING provider 回执未退款但 Vault 未启用，保持未决: op=" + op);
            return false;
        }
        // 可信回执明确回答“尚未退款”：先原子消费唯一重试权（REFUNDING→REFUND_RETRYING 落盘），
        // 转换失败绝不调用 deposit；转换成功后只允许一次 attemptDepositAndFinalize。
        if (!storage.markClaimRefundRetryingNow(op)) {
            refreshQueuedRecord(op);
            plugin.getLogger().warning("持久化 REFUND_RETRYING 失败，未调用 Vault 重试 deposit: op=" + op
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return false;
        }
        com.xrsearch.storage.ClaimJournal.ClaimRecord persisted = findLatestClaimRecord(op);
        com.xrsearch.storage.ClaimJournal.ClaimRecord queued = persisted != null ? persisted : record;
        reconciliationQueue.put(op, queued);
        return attemptDepositAndFinalize(queued, balanceBeforeRefund, actor);
    }

    /**
     * P0-01（r8/r9）：管理员显式录入人工核对结果——确认该 operationId 的退款资金已到账。
     * <p>
     * <b>线程约定（P2-01）：</b>包含审计 fsync 与 WAL 写入，必须在后台/异步线程调用；
     * 服务器主线程或 Folia 区域线程会在最开头立即返回 {@link ManualReconciliationResult#REJECTED}，
     * 不发生任何 FileChannel/force、Vault、余额或 WAL 变更。服务器线程请使用
     * {@link #confirmRefundCreditedAsync(String, String, java.util.function.Consumer)}。
     * 只补写 REFUNDED 终态（允许 REFUNDING/REFUND_RETRYING），绝不再调用 deposit。
     */
    public ManualReconciliationResult confirmRefundCreditedResult(String operationId, String actor) {
        if (ServerThreads.isServerThread()) {
            // P2-01：最开头 fail-closed，禁止在主线程/区域线程做任何审计 IO、WAL 或经济调用。
            return ManualReconciliationResult.REJECTED;
        }
        if (operationId == null || operationId.trim().isEmpty()) {
            return ManualReconciliationResult.REJECTED;
        }
        if (!reconciliationInFlight.add(operationId)) {
            plugin.getLogger().warning("人工核对被拒绝：同一 operationId 正在处理中: op=" + operationId
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return ManualReconciliationResult.REJECTED;
        }
        try {
            com.xrsearch.storage.ClaimJournal.ClaimRecord record = findLatestClaimRecord(operationId);
            if (record == null
                    || (record.state != com.xrsearch.storage.ClaimJournal.State.REFUNDING
                    && record.state != com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING)) {
                return ManualReconciliationResult.REJECTED;
            }
            if (!appendManualAudit(operationId, actor, "confirm-credited", "start")) {
                return ManualReconciliationResult.REJECTED;
            }
            boolean ok = confirmRefunded(record, false, actor);
            appendManualAudit(operationId, actor, "confirm-credited", ok ? "refunded-terminal" : "terminal-failed");
            return ok ? ManualReconciliationResult.SETTLED : ManualReconciliationResult.UNKNOWN;
        } finally {
            reconciliationInFlight.remove(operationId);
        }
    }

    /**
     * P0-01（r8/r9）：管理员显式录入人工核对结果——确认该 operationId 的退款资金未到账。
     * <p>
     * 只有记录处于 REFUNDING 时才会先原子落盘 REFUNDING→REFUND_RETRYING（消费唯一一次重试权），
     * 落盘成功后才调用一次 deposit；若到达时已是 REFUND_RETRYING（人工重试已消费）、REFUNDED
     * 或其它状态，立即拒绝且不调用 deposit。结果未知/终态写失败仍保持 REFUND_RETRYING，后续
     * 重复确认与重启恢复都不会再次加款，只能由 confirm-credited 或可信 provider 回执补终态。
     * <p>
     * <b>线程约定（P2-01）：</b>包含审计 fsync、WAL 写入与 Vault 调用，必须在后台/异步线程调用；
     * 服务器主线程或 Folia 区域线程会在最开头立即返回 {@link ManualReconciliationResult#REJECTED}，
     * 不发生任何 FileChannel/force、Vault、余额或 WAL 变更。服务器线程请使用
     * {@link #confirmRefundNotCreditedAndRetryAsync(String, String, java.util.function.Consumer)}。
     */
    public ManualReconciliationResult confirmRefundNotCreditedAndRetryResult(String operationId, String actor) {
        if (ServerThreads.isServerThread()) {
            // P2-01：最开头 fail-closed，禁止在主线程/区域线程做任何审计 IO、WAL 或经济调用。
            return ManualReconciliationResult.REJECTED;
        }
        if (operationId == null || operationId.trim().isEmpty()) {
            return ManualReconciliationResult.REJECTED;
        }
        if (!reconciliationInFlight.add(operationId)) {
            plugin.getLogger().warning("人工核对被拒绝：同一 operationId 正在处理中: op=" + operationId
                    + " 操作人=" + (actor == null ? "未知" : actor));
            return ManualReconciliationResult.REJECTED;
        }
        try {
            com.xrsearch.storage.ClaimJournal.ClaimRecord record = findLatestClaimRecord(operationId);
            if (record == null) {
                return ManualReconciliationResult.REJECTED;
            }
            if (record.state == com.xrsearch.storage.ClaimJournal.State.REFUND_RETRYING) {
                plugin.getLogger().warning("人工重试被拒绝：REFUND_RETRYING 状态表明唯一一次重试已持久化消费，"
                        + "绝不再次调用 Vault.deposit；只能核对到账后用 confirm-credited 补终态: op=" + operationId
                        + " 操作人=" + (actor == null ? "未知" : actor));
                return ManualReconciliationResult.REJECTED;
            }
            if (record.state != com.xrsearch.storage.ClaimJournal.State.REFUNDING) {
                return ManualReconciliationResult.REJECTED;
            }
            if (Boolean.TRUE.equals(com.xrsearch.hook.VaultHook.verifyRefunded(operationId))) {
                plugin.getLogger().warning("人工确认未退款被拒绝：provider 回执已确认到账，"
                        + "请使用 confirm-credited 只补终态: op=" + operationId);
                return ManualReconciliationResult.REJECTED;
            }
            if (!com.xrsearch.hook.VaultHook.isEnabled()) {
                plugin.getLogger().warning("人工确认未退款但 Vault 未启用，未发起重试 deposit: op=" + operationId);
                return ManualReconciliationResult.REJECTED;
            }
            if (!appendManualAudit(operationId, actor, "confirm-not-credited", "start")) {
                return ManualReconciliationResult.REJECTED;
            }
            // 关键互斥：先原子持久化 REFUNDING→REFUND_RETRYING（force 落盘）消费唯一重试权，
            // 成功前绝不调用 deposit；崩溃在转换前不会加款且可重试，转换后崩溃/重复确认绝不再加款。
            if (!storage.markClaimRefundRetryingNow(operationId)) {
                refreshQueuedRecord(operationId);
                appendManualAudit(operationId, actor, "confirm-not-credited", "retry-state-not-persisted");
                plugin.getLogger().warning("持久化 REFUND_RETRYING 消费状态失败，未调用 Vault.deposit: op="
                        + operationId + " 操作人=" + (actor == null ? "未知" : actor));
                return ManualReconciliationResult.REJECTED;
            }
            com.xrsearch.storage.ClaimJournal.ClaimRecord persisted = findLatestClaimRecord(operationId);
            com.xrsearch.storage.ClaimJournal.ClaimRecord queued = persisted != null ? persisted : record;
            reconciliationQueue.put(operationId, queued);
            boolean ok = attemptDepositAndFinalize(queued, queued.balanceBeforeRefund, actor);
            appendManualAudit(operationId, actor, "confirm-not-credited", ok ? "refunded-terminal" : "retry-not-settled");
            return ok ? ManualReconciliationResult.SETTLED : ManualReconciliationResult.UNKNOWN;
        } finally {
            reconciliationInFlight.remove(operationId);
        }
    }

    /** 兼容旧公共 API：返回是否已结算成功（SETTLED）。 */
    public boolean confirmRefundCredited(String operationId, String actor) {
        return confirmRefundCreditedResult(operationId, actor) == ManualReconciliationResult.SETTLED;
    }

    /** 兼容旧公共 API：返回是否已结算成功（SETTLED）；UNKNOWN/REJECTED 均返回 false。 */
    public boolean confirmRefundNotCreditedAndRetry(String operationId, String actor) {
        return confirmRefundNotCreditedAndRetryResult(operationId, actor)
                == ManualReconciliationResult.SETTLED;
    }

    /** 异步包装：任意线程可安全入队，在异步线程执行人工确认，结果通过回调返回。 */
    public void confirmRefundCreditedAsync(final String operationId, final String actor,
                                           final Consumer<ManualReconciliationResult> callback) {
        runManualReconciliationAsync(callback, new java.util.concurrent.Callable<ManualReconciliationResult>() {
            @Override
            public ManualReconciliationResult call() {
                return confirmRefundCreditedResult(operationId, actor);
            }
        });
    }

    /** 异步包装：任意线程可安全入队，在异步线程执行唯一一次人工重试，结果通过回调返回。 */
    public void confirmRefundNotCreditedAndRetryAsync(final String operationId, final String actor,
                                                      final Consumer<ManualReconciliationResult> callback) {
        runManualReconciliationAsync(callback, new java.util.concurrent.Callable<ManualReconciliationResult>() {
            @Override
            public ManualReconciliationResult call() {
                return confirmRefundNotCreditedAndRetryResult(operationId, actor);
            }
        });
    }

    private void runManualReconciliationAsync(final Consumer<ManualReconciliationResult> callback,
                                              final java.util.concurrent.Callable<ManualReconciliationResult> task) {
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    ManualReconciliationResult result;
                    try {
                        result = task.call();
                    } catch (Throwable failure) {
                        plugin.getLogger().warning("人工对账异步任务异常，结果未知需核对: " + failure.getMessage());
                        result = ManualReconciliationResult.UNKNOWN;
                    }
                    deliverManualResult(callback, result);
                }
            });
        } catch (Throwable failure) {
            plugin.getLogger().warning("人工对账异步调度失败，未发起经济动作: " + failure.getMessage());
            deliverManualResult(callback, ManualReconciliationResult.REJECTED);
        }
    }

    private void deliverManualResult(Consumer<ManualReconciliationResult> callback,
                                     ManualReconciliationResult result) {
        if (callback == null) {
            return;
        }
        try {
            callback.accept(result);
        } catch (Throwable failure) {
            plugin.getLogger().warning("人工对账回调异常: " + failure.getMessage());
        }
    }

    /** 追加显式人工核对审计行（带 fsync）；写失败时拒绝继续经济动作，保持 fail-closed。 */
    private boolean appendManualAudit(String operationId, String actor, String decision, String outcome) {
        String line = System.currentTimeMillis() + "\top=" + sanitizeAudit(operationId)
                + "\tactor=" + sanitizeAudit(actor == null ? "unknown" : actor)
                + "\tdecision=" + sanitizeAudit(decision)
                + "\toutcome=" + sanitizeAudit(outcome) + "\n";
        java.io.File auditFile = new java.io.File(plugin.getDataFolder(), "claims.journal.manual-audit.log");
        try {
            java.io.File parent = auditFile.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                plugin.getLogger().warning("无法创建人工核对审计目录: " + parent.getAbsolutePath());
                return false;
            }
            java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    auditFile.toPath(), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.APPEND);
            try {
                channel.write(java.nio.ByteBuffer.wrap(line.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                channel.force(true);
            } finally {
                channel.close();
            }
            return true;
        } catch (Throwable failure) {
            plugin.getLogger().warning("写入人工核对审计失败，拒绝继续经济动作: op=" + operationId
                    + " 原因=" + failure.getMessage());
            return false;
        }
    }

    private static String sanitizeAudit(String value) {
        if (value == null) {
            return "null";
        }
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** P0-02：异步线程读取并解析 points.yml，返回不触碰运行期状态的快照。 */
    public SearchPersistence.LoadStage stageLoad() {
        return persistence.stageLoad();
    }

    /** P0-02：主线程一次性应用异步构建的 points.yml 快照。 */
    public void applyStagedLoad(SearchPersistence.LoadStage stage) {
        persistence.applyStagedLoad(stage);
    }

    /** 标记 points.yml 需要保存；持久化层负责合并同一秒内的多次写入。 */
    public void save() {
        persistence.save();
    }

    /** 重载前落盘尚未保存的改动。 */
    public void flushIfDirty() {
        persistence.flushIfDirty();
    }

    /** 管理命令/关服用：立即同步写盘。 */
    public boolean saveNow() {
        return persistence.saveNow();
    }

    /** 仅当 points 文件已成功落盘时返回 true；供关闭流程/测试检查。 */
    public boolean hasUnsavedPoints() {
        return persistence.hasPendingOrFailedWrite();
    }

    /** 关服时等待异步写盘完成；超时返回 false，由调用方记录。 */
    public boolean awaitPendingWrites(long timeoutMillis) {
        return persistence.awaitPending(timeoutMillis);
    }

    /**
     * 批量删除点位冷却。管理命令/解绑不应因为存储短暂故障而直接抛异常：
     * 点位映射仍按内存结果继续处理，旧冷却最多让该点暂时不可搜，
     * 管理员可用 /xrs reset 再清一次，不能把已经完成的绑定/解绑卡死。
     */
    protected int removeCooldownsQuietly(final Collection<String> keys, final String action) {
        if (keys == null || keys.isEmpty()) {
            return 0;
        }
        final java.util.List<String> snapshot = new ArrayList<String>(keys);
        if (ServerThreads.isServerThread()) {
            // P0-01：事件/命令线程绝不执行 JDBC 删除；异步执行并显式记录失败。
            try {
                Scheduler.runAsync(new Runnable() {
                    @Override
                    public void run() {
                        Storage.DeleteResult result = storage.removePointsChecked(snapshot);
                        if (!result.success) {
                            plugin.getLogger().warning(action + "失败（异步删除未确认成功，可重试）: "
                                    + snapshot.size() + " 项");
                        }
                    }
                });
            } catch (Throwable failure) {
                plugin.getLogger().warning(action + "异步调度失败: " + failure.getMessage());
            }
            return 0;
        }
        try {
            Storage.DeleteResult result = storage.removePointsChecked(snapshot);
            if (!result.success) {
                plugin.getLogger().warning(action + "失败（删除未确认成功，可重试）");
            }
            return result.affected;
        } catch (Throwable exception) {
            plugin.getLogger().warning(action + "失败（已继续处理点位）: " + exception.getMessage());
            return 0;
        }
    }

    /** 批量删除某个玩家的冷却；异常处理语义与 {@link #removeCooldownsQuietly(Collection, String)} 一致。 */
    protected int removePlayerCooldownsQuietly(final UUID uuid, final Collection<String> keys,
                                               final String action) {
        if (uuid == null || keys == null || keys.isEmpty()) {
            return 0;
        }
        final java.util.List<String> snapshot = new ArrayList<String>(keys);
        if (ServerThreads.isServerThread()) {
            try {
                Scheduler.runAsync(new Runnable() {
                    @Override
                    public void run() {
                        Storage.DeleteResult result = storage.removeChecked(uuid, snapshot);
                        if (!result.success) {
                            plugin.getLogger().warning(action + "失败（异步删除未确认成功，可重试）: "
                                    + snapshot.size() + " 项");
                        }
                    }
                });
            } catch (Throwable failure) {
                plugin.getLogger().warning(action + "异步调度失败: " + failure.getMessage());
            }
            return 0;
        }
        try {
            Storage.DeleteResult result = storage.removeChecked(uuid, snapshot);
            if (!result.success) {
                plugin.getLogger().warning(action + "失败（删除未确认成功，可重试）");
            }
            return result.affected;
        } catch (Throwable exception) {
            plugin.getLogger().warning(action + "失败（已继续处理点位）: " + exception.getMessage());
            return 0;
        }
    }

    private Consumer<Boolean> onceConsumer(final Consumer<Boolean> completion) {
        if (completion == null) {
            return null;
        }
        final java.util.concurrent.atomic.AtomicBoolean done =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        return new Consumer<Boolean>() {
            @Override
            public void accept(Boolean value) {
                if (done.compareAndSet(false, true)) {
                    completion.accept(value);
                }
            }
        };
    }

    private void notifyCompletion(Consumer<Boolean> completion, boolean ok) {
        if (completion == null) {
            return;
        }
        try {
            completion.accept(Boolean.valueOf(ok));
        } catch (Throwable exception) {
            plugin.getLogger().warning("冷却写入完成回调异常: " + exception.getMessage());
        }
    }

    /**
     * 写冷却：走 Storage 异步接口，SQL 实现只入队（非阻塞），YAML 默认实现同步回调。
     * 失败时保留内存兜底，供 remaining()/tryStart 失败关闭。
     */
    protected void storeLastLoot(final UUID uuid, final String pointKey, final long time) {
        storeLastLoot(uuid, pointKey, time, null);
    }

    /**
     * 写冷却；带 reservationId 时走 commitLootAsync，只有数据库真正提交成功后才释放跨服占位。
     * 失败时底层批次会保留重试/outbox，此处只更新短期内存兜底供失败关闭读取使用。
     */
    protected void storeLastLoot(final UUID uuid, final String pointKey, final long time,
                                 final String reservationId) {
        storeLastLoot(uuid, pointKey, time, reservationId, null);
    }

    protected void storeLastLoot(final UUID uuid, final String pointKey, final long time,
                                 final String reservationId, final Consumer<Boolean> completion) {
        final Consumer<Boolean> callback = new Consumer<Boolean>() {
            @Override
            public void accept(Boolean result) {
                boolean ok = Boolean.TRUE.equals(result);
                handleStoreResult(uuid, pointKey, time, ok, null);
                notifyCompletion(completion, ok);
            }
        };
        try {
            if (reservationId != null) {
                storage.commitLootAsync(uuid, pointKey, time, reservationId, callback);
            } else {
                storage.setLastLootAsync(uuid, pointKey, time, callback);
            }
        } catch (Throwable exception) {
            if (reservationId != null) {
                try {
                    storage.releaseReservationAsync(uuid, pointKey, reservationId);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerDataLayer.java:407", t);
                    // 占位按 TTL 过期
                }
            }
            handleStoreResult(uuid, pointKey, time, false, exception);
            notifyCompletion(completion, false);
        }
    }

    private void handleStoreResult(UUID uuid, String pointKey, long time, boolean ok, Throwable error) {
        if (settings.debug) {
            if (error != null) {
                settings.debug("冷却写入异常: 玩家=" + uuid + " key=" + pointKey
                        + " 原因=" + error.getMessage());
            } else {
                settings.debug("冷却写入: 玩家=" + uuid + " key=" + pointKey + " 时间=" + time + " 成功=" + ok);
            }
        }
        if (ok) {
            fallbackRemove(uuid, pointKey);
        } else if (!fallbackPut(uuid, pointKey, time) && fallback.markLimitWarned()) {
            plugin.getLogger().warning("存储写入持续失败，冷却兜底已超过 " + FallbackCooldownStore.MAX_ENTRIES
                    + " 条；后续记录不再进入内存兜底（读取失败仍会按冷却处理）。");
        }
    }

    /**
     * 异步读冷却：由 Storage 异步实现投递到后台线程（SqlStorage 在 Scheduler.runAsync 中查库），
     * 回调再把结果切回玩家区域继续抽奖/开会话；YAML 默认实现在调用线程立即回调。
     * 数据库读取异常时，如果有内存兜底就用兜底，否则返回 ERROR 交给调用方失败关闭。
     */
    protected void readLastLootAsync(final UUID uuid, final String pointKey, final Consumer<Long> callback) {
        final Long fallback = fallbackGet(uuid, pointKey);
        try {
            storage.getLastLootAsync(uuid, pointKey, new Consumer<Long>() {
                @Override
                public void accept(Long result) {
                    long value = result == null ? Storage.ERROR : result.longValue();
                    callback.accept(mergeFallback(value, fallback));
                }
            });
        } catch (Throwable exception) {
            if (settings.debug) {
                settings.debug("冷却异步读取异常: 玩家=" + uuid + " key=" + pointKey
                        + " 原因=" + exception.getMessage());
            }
            callback.accept(mergeFallback(Storage.ERROR, fallback));
        }
    }

    private static long mergeFallback(long value, Long fallback) {
        if (value == Storage.ERROR) {
            return fallback == null ? Storage.ERROR : fallback.longValue();
        }
        if (fallback != null && fallback.longValue() > value) {
            return fallback.longValue();
        }
        return value;
    }

    /** 读冷却（同步，供命令/对外 API 的 remaining 使用；搜刮热路径不走这里） */
    protected long readLastLoot(UUID uuid, String pointKey) {
        Long fallback = fallbackGet(uuid, pointKey);
        long value;
        try {
            value = storage.readLastLootSync(uuid, pointKey);
        } catch (Throwable exception) {
            value = Storage.ERROR;
            if (settings.debug) {
                settings.debug("冷却读取异常: 玩家=" + uuid + " key=" + pointKey
                        + " 原因=" + exception.getMessage());
            }
        }
        return mergeFallback(value, fallback);
    }

    /** 取某个玩家/点位的兜底时间；没有时返回 null。 */
    protected Long fallbackGet(UUID uuid, String pointKey) {
        return fallback.get(uuid, pointKey);
    }

    /** 写入兜底时间；达到上限且没有旧记录时返回 false。 */
    protected boolean fallbackPut(UUID uuid, String pointKey, long time) {
        return fallback.put(uuid, pointKey, time);
    }

    /** 清除某个玩家/点位的内存兜底。 */
    protected void clearFallback(UUID uuid, String pointKey) {
        fallback.remove(uuid, pointKey);
    }

    /** 移除一个玩家/点位的兜底；没有记录时不改变计数。 */
    protected void fallbackRemove(UUID uuid, String pointKey) {
        fallback.remove(uuid, pointKey);
    }

    /** 点位被删除时清除它的所有内存兜底。 */
    protected void clearFallbackForPoint(String pointKey) {
        fallback.removePoint(pointKey);
    }

    /** 批量清除多个点位的兜底。 */
    protected void clearFallbackForPoints(Set<String> pointKeys) {
        fallback.removePoints(pointKeys);
    }

    /** 删除一个点位的全部分组。 */
    protected void fallbackRemovePoint(String pointKey) {
        fallback.removePoint(pointKey);
    }

    /** 清空全部兜底。 */
    protected void fallbackClear() {
        fallback.clear();
    }

    /** 冷却时间加法：任何溢出都按“永久”处理，绝不能让 long 回绕成负数绕过冷却。 */
    protected static long addClamped(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        return base > Long.MAX_VALUE - delta ? Long.MAX_VALUE : base + delta;
    }

    /** 整点向上取整；乘法溢出时回退到永久。 */
    protected static long roundUpClamped(long value, long unit) {
        if (unit <= 0L) {
            return value;
        }
        long cycles = value / unit;
        if (cycles >= Long.MAX_VALUE / unit) {
            return Long.MAX_VALUE;
        }
        return (cycles + 1L) * unit;
    }

    /**
     * 剩余冷却毫秒，0 表示可以搜刮。
     * 同步入口保留给命令/对外 API；搜刮热路径使用 remainingFromLast(异步读到的 last)。
     */
    public long remaining(SearchPoint point, Player player) {
        if (point == null || point.isPreview()) {
            return 0L;
        }
        LootTable table = plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null) {
            // 点位仍指向已删除的表时不能把“无表”当成“无冷却”放行；
            // 正常开箱入口会先拒绝该点位，这里再失败关闭，保护 API / 命令调用方。
            return Long.MAX_VALUE;
        }
        if (table.getResetMillis() == 0) {
            return 0L;
        }
        // 个人冷却必须有玩家上下文；没有玩家时失败关闭，绝不能当作“无冷却”放行。
        if (player == null && !table.isGlobal()) {
            return Long.MAX_VALUE;
        }
        long now = System.currentTimeMillis();
        // 现实方块的全服冷却在 points.yml 里存的是“下次可搜刮时间”，
        // 未到期时无需读库，直接返回剩余时间（与原同步实现一致，避免额外 IO）。
        if (!point.isVirtual() && table.isGlobal() && table.getResetMillis() >= 0) {
            long deadline = point.getGlobalResetAt();
            if (deadline > now) {
                return deadline - now;
            }
        }
        long last;
        if (table.getResetMillis() < 0) {
            if (point.isVirtual()) {
                last = readLastLoot(table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key());
            } else if (table.isGlobal()) {
                // 物理全服一次性点仍以 points.yml 的哨兵为主；同时兼容重载窗口里
                // 旧会话写入存储的全局哨兵，避免重载后旧点对象被替换而丢失永久冷却。
                last = point.getGlobalResetAt() > 0 ? 1L
                        : readLastLoot(GLOBAL_UUID, point.key());
            } else {
                last = readLastLoot(player.getUniqueId(), point.key());
            }
        } else if (!point.isVirtual() && table.isGlobal()) {
            // 旧会话可能在 reload 后（新 points.yml 已加载）才落冷却；
            // 物理全服点额外查一次存储，避免这段窗口丢失冷却导致重复搜刮。
            last = readLastLoot(GLOBAL_UUID, point.key());
        } else {
            last = readLastLoot(
                    table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key());
        }
        return remainingFromLast(point, player, last, now);
    }

    /**
     * 异步计算剩余冷却（P0-01）：服务器主线程/区域线程入口必须使用本方法，
     * readLastLoot 交给 Storage 异步实现，再把结果通过回调交还调用方（callback 可能在后台线程，
     * 命令层应再经 Scheduler.run/runFor 切回正确线程）。
     */
    public void remainingAsync(final SearchPoint point, final Player player,
                               final Consumer<Long> callback) {
        if (point == null || point.isPreview()) {
            if (callback != null) callback.accept(Long.valueOf(0L));
            return;
        }
        final LootTable table = plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null) {
            if (callback != null) callback.accept(Long.valueOf(Long.MAX_VALUE));
            return;
        }
        if (table.getResetMillis() == 0) {
            if (callback != null) callback.accept(Long.valueOf(0L));
            return;
        }
        if (player == null && !table.isGlobal()) {
            if (callback != null) callback.accept(Long.valueOf(Long.MAX_VALUE));
            return;
        }
        final long now = System.currentTimeMillis();
        if (!point.isVirtual() && table.isGlobal() && table.getResetMillis() >= 0) {
            long deadline = point.getGlobalResetAt();
            if (deadline > now) {
                if (callback != null) callback.accept(Long.valueOf(deadline - now));
                return;
            }
        }
        final UUID uuid;
        if (table.getResetMillis() < 0) {
            if (point.isVirtual()) {
                uuid = table.isGlobal() ? GLOBAL_UUID : player.getUniqueId();
            } else if (table.isGlobal()) {
                if (point.getGlobalResetAt() > 0) {
                    if (callback != null) {
                        callback.accept(Long.valueOf(remainingFromLast(point, player, 1L, now)));
                    }
                    return;
                }
                uuid = GLOBAL_UUID;
            } else {
                uuid = player.getUniqueId();
            }
        } else {
            uuid = table.isGlobal() ? GLOBAL_UUID : player.getUniqueId();
        }
        readLastLootAsync(uuid, point.key(), new Consumer<Long>() {
            @Override
            public void accept(Long last) {
                long value = last == null ? Storage.ERROR : last.longValue();
                if (callback != null) {
                    callback.accept(Long.valueOf(remainingFromLast(point, player, value, now)));
                }
            }
        });
    }

    /**
     * 用已经异步读取并合并兜底后的 last 计算剩余冷却。
     * 必须与 remaining() 的判定完全一致：ERROR 失败关闭、一次性永久、全服 deadline 优先。
     */
    protected long remainingFromLast(SearchPoint point, Player player, long last, long now) {
        if (point == null || point.isPreview()) {
            return 0L;
        }
        LootTable table = plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null) {
            return Long.MAX_VALUE;
        }
        if (table.getResetMillis() == 0) {
            return 0L;
        }
        if (player == null && !table.isGlobal()) {
            return Long.MAX_VALUE;
        }
        if (table.getResetMillis() < 0) {
            // 物理全服一次性点以 points.yml 哨兵为准；其余按 last 是否成功写入判断。
            if (!point.isVirtual() && table.isGlobal() && point.getGlobalResetAt() > 0) {
                last = 1L;
            }
            if (last == Storage.ERROR) {
                return Long.MAX_VALUE;
            }
            return last > 0 ? Long.MAX_VALUE : 0L;
        }
        long nowValue = now;
        if (!point.isVirtual() && table.isGlobal()) {
            long deadline = point.getGlobalResetAt();
            if (deadline > nowValue) {
                return deadline - nowValue;
            }
            if (last == Storage.ERROR) {
                return Long.MAX_VALUE;
            }
            if (last <= 0L) {
                return 0L;
            }
            long reset = table.getResetMillis();
            long storedDeadline = table.isRoundDown() && reset > 0
                    ? roundUpClamped(last, reset) : addClamped(last, reset);
            return Math.max(0L, storedDeadline - nowValue);
        }
        if (settings.debug) {
            settings.debug("冷却读取: 玩家=" + (table.isGlobal() ? "GLOBAL" : player.getName())
                    + " key=" + point.key() + " last=" + last + " reset=" + table.getResetMillis()
                    + " now=" + nowValue);
        }
        if (last == Storage.ERROR) {
            // 数据库读取失败时失败关闭：宁可显示“永久”也不能让全服在故障期间无限刷取。
            return Long.MAX_VALUE;
        }
        if (last <= 0) {
            return 0L;
        }
        long reset = table.getResetMillis();
        long deadline = addClamped(last, reset);
        // round-down：把上次搜刮时间向下取整到冷却单位，实现“整点刷新”
        if (table.isRoundDown() && reset > 0) {
            deadline = roundUpClamped(last, reset);
        }
        return Math.max(0L, deadline - nowValue);
    }

    /** 是否仍在冷却中 */
    public boolean isOnCooldown(SearchPoint point, Player player) {
        if (point == null || player == null) {
            return true;
        }
        if (player.hasPermission("xrsearch.bypass")) {
            return false;
        }
        return remaining(point, player) > 0;
    }

    /** 记录已搜刮 */
    public void markLooted(SearchPoint point, Player player) {
        markLooted(point, player, null);
    }

    /**
     * 记录已搜刮，并使用会话开始时持有的表计算冷却。
     * <p>
     * 会话进行期间管理员可能重载/改绑点位；如果这里重新按 point 当前绑定取表，
     * 就会用新表的 reset-time 结算旧会话，轻则冷却时长错误，重则把一次性点写成可重复搜刮。
     * 外部 API 仍可调用上面的两参数版本，按当前绑定解析。
     */
    public void markLooted(SearchPoint point, Player player, LootTable sessionTable) {
        markLooted(point, player, sessionTable, null, null, null, null);
    }

    /** 带跨服占位凭据的结算入口；所有 storeLastLoot 调用都携带同一 reservationId。 */
    public void markLooted(SearchPoint point, Player player, LootTable sessionTable,
                           final String reservationId, final UUID reservationOwner,
                           final String reservationKey) {
        markLooted(point, player, sessionTable, reservationId, reservationOwner, reservationKey, null);
    }

    /**
     * 结算入口（带持久化完成回调）：回调仅在数据库/文件真正写入成功后收到 true，
     * 调用方据此决定是否发放额外奖励，避免“写盘失败但仍发奖”。
     */
    public void markLooted(SearchPoint point, Player player, LootTable sessionTable,
                           final String reservationId, final UUID reservationOwner,
                           final String reservationKey, final Consumer<Boolean> completion) {
        final Consumer<Boolean> once = onceConsumer(completion);
        if (point == null || point.isPreview()) {
            notifyCompletion(once, true);
            return;
        }
        LootTable table = sessionTable != null
                ? sessionTable : plugin.getLootManager().getTable(point.getPrimaryTable());
        if (table == null || table.getResetMillis() == 0) {
            notifyCompletion(once, true);
            return;
        }
        if (player == null && !table.isGlobal()) {
            // 个人冷却没有玩家 UUID 时不能写入；全局点仍可继续记 GLOBAL_UUID。
            notifyCompletion(once, false);
            return;
        }
        long now = System.currentTimeMillis();
        if (point.isVirtual()) {
            storeLastLoot(table.isGlobal() ? GLOBAL_UUID : player.getUniqueId(), point.key(), now, reservationId, once);
            // 虚拟点不在 points.yml 里；只有映射新增/变化时才需要写点位文件。
            // 每次虚拟点都全量写 1 万点会制造无意义的磁盘 IO。
            // 映射必须保存完整多表 spec，不能只写主表：CE/IA 自动绑定支持逗号多表，
            // 只写主表会让重启后的虚拟点丢失副表奖励。
            String spec = SearchPoint.canonicalTable(point.getTable());
            if (spec.isEmpty()) {
                spec = table.getName();
            }
            String previous = points.virtualGet(point.key());
            if (previous != null
                    && SearchPoint.canonicalTable(previous).equalsIgnoreCase(spec)) {
                // 映射已存在：冷却已经写入 Storage，不需要为了同一张表全量写 points.yml。
                return;
            }
            if (previous == null && points.virtualSize() >= MAX_VIRTUAL_TABLES) {
                if (!virtualLimitWarned) {
                    virtualLimitWarned = true;
                    plugin.getLogger().warning("虚拟点映射超过 " + MAX_VIRTUAL_TABLES
                            + " 条，新 CE/IA 方块不再写入 points.yml（冷却仍生效）。");
                }
                return;
            }
            points.virtualPut(point.key(), spec);
            save();
            return;
        }
        if (table.getResetMillis() < 0) {
            // 一次性搜刮点：写入哨兵值，之后 remaining 返回“永久”
            if (table.isGlobal()) {
                point.setGlobalResetAt(Long.MAX_VALUE);
                storeLastLoot(GLOBAL_UUID, point.key(), now, reservationId, once);
                save();
            } else {
                storeLastLoot(player.getUniqueId(), point.key(), now, reservationId, once);
            }
            return;
        }
        if (settings.debug) {
            settings.debug("记录冷却: key=" + point.key() + " 表=" + table.getName());
        }
        long reset = table.getResetMillis();
        long next = addClamped(now, reset);
        if (table.isRoundDown() && reset > 0) {
            // 全局点存的是“下次可搜时间”，必须在这里就按整点取整；
            // 否则 remaining() 对全局点直接返回 deadline，round-down 会失效。
            next = roundUpClamped(now, reset);
        }
        if (table.isGlobal()) {
            point.setGlobalResetAt(next);
            // 除 points.yml 的“下次可搜时间”外，再落一条全服记录；
            // 主要覆盖 Folia 重载时旧会话在新点位加载后才结束的窗口。
            storeLastLoot(GLOBAL_UUID, point.key(), now, reservationId, once);
            save();
        } else {
            storeLastLoot(player.getUniqueId(), point.key(), now, reservationId, once);
        }
    }

    /**
     * 异步重置某玩家冷却（P0-01/P1-05）：主/区域线程只做内存快照，JDBC 在异步线程执行；
     * 只有存储确认全量成功后回调才清除兜底并返回 success，失败保留/恢复内存冷却供重试。
     */
    public synchronized void resetPlayerAsync(final Player player, final String tableName,
                                              final Consumer<Storage.DeleteResult> callback) {
        if (player == null) {
            if (callback != null) {
                callback.accept(Storage.DeleteResult.failed(0));
            }
            return;
        }
        boolean all = tableName == null || tableName.equalsIgnoreCase("all");
        List<String> personalKeys = new ArrayList<String>();
        List<String> globalKeys = new ArrayList<String>();
        final Map<String, Long> oldResets = new LinkedHashMap<String, Long>();
        boolean pointsChanged = false;
        for (SearchPoint point : points.values()) {
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            personalKeys.add(point.key());
            if (point.getGlobalResetAt() != 0L) {
                oldResets.put(point.key(), Long.valueOf(point.getGlobalResetAt()));
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
            LootTable pointTable = plugin.getLootManager().getTable(point.getPrimaryTable());
            if (pointTable != null && pointTable.isGlobal()) {
                globalKeys.add(point.key());
            }
        }
        for (Map.Entry<String, String> entry : new ArrayList<Map.Entry<String, String>>(points.virtualEntrySet())) {
            if (!all && !isPrimarySpec(entry.getValue(), tableName)) {
                continue;
            }
            personalKeys.add(entry.getKey());
            LootTable virtualTable = plugin.getLootManager().getTable(primaryTableOfSpec(entry.getValue()));
            if (virtualTable != null && virtualTable.isGlobal()) {
                globalKeys.add(entry.getKey());
            }
        }
        if (pointsChanged) {
            save();
        }
        final UUID playerId = player.getUniqueId();
        final List<String> personal = new ArrayList<String>(personalKeys);
        final List<String> globals = new ArrayList<String>(globalKeys);
        final boolean changed = pointsChanged;
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    Storage.DeleteResult personalResult = personal.isEmpty()
                            ? Storage.DeleteResult.ok(0) : storage.removeChecked(playerId, personal);
                    Storage.DeleteResult globalResult = globals.isEmpty()
                            ? Storage.DeleteResult.ok(0) : storage.removePointsChecked(globals);
                    final Storage.DeleteResult combined = Storage.DeleteResult.ok(
                            personalResult.affected + globalResult.affected);
                    final Storage.DeleteResult reported = personalResult.success && globalResult.success
                            ? combined : Storage.DeleteResult.failed(combined.affected);
                    runOnMain(new Runnable() {
                        @Override
                        public void run() {
                            if (reported.success) {
                                for (String key : personal) {
                                    clearFallback(playerId, key);
                                    clearFallback(GLOBAL_UUID, key);
                                }
                                for (String key : globals) {
                                    clearFallback(playerId, key);
                                    clearFallback(GLOBAL_UUID, key);
                                }
                            } else {
                                restoreResets(oldResets);
                                if (changed) {
                                    save();
                                }
                            }
                            if (callback != null) {
                                callback.accept(reported);
                            }
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            restoreResets(oldResets);
            if (changed) {
                save();
            }
            if (callback != null) {
                callback.accept(Storage.DeleteResult.failed(0));
            }
        }
    }

    /**
     * 异步按表重置冷却（P0-01/P1-05）。存储删除确认成功后才清空内存兜底并回调，
     * 失败则恢复 globalResetAt 快照并保留内存兜底，命令层不得发送成功提示。
     */
    public synchronized void resetTableAsync(final String tableName,
                                             final Consumer<Storage.DeleteResult> callback) {
        final boolean all = tableName != null && tableName.equalsIgnoreCase("all");
        final Set<String> keys = new HashSet<String>();
        final Map<String, Long> oldResets = new LinkedHashMap<String, Long>();
        boolean pointsChanged = false;
        for (SearchPoint point : points.values()) {
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            keys.add(point.key());
            if (point.getGlobalResetAt() != 0L) {
                oldResets.put(point.key(), Long.valueOf(point.getGlobalResetAt()));
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
        }
        for (Map.Entry<String, String> entry : points.virtualEntrySet()) {
            if (all || isPrimarySpec(entry.getValue(), tableName)) {
                keys.add(entry.getKey());
            }
        }
        if (pointsChanged) {
            save();
        }
        final List<String> keyList = new ArrayList<String>(keys);
        final boolean changed = pointsChanged;
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    Storage.DeleteResult result = keyList.isEmpty()
                            ? Storage.DeleteResult.ok(0) : storage.removePointsChecked(keyList);
                    final Storage.DeleteResult reported = result;
                    runOnMain(new Runnable() {
                        @Override
                        public void run() {
                            if (reported.success) {
                                if (all) {
                                    fallbackClear();
                                } else {
                                    for (String key : keyList) {
                                        fallbackRemovePoint(key);
                                    }
                                }
                            } else {
                                restoreResets(oldResets);
                                if (changed) {
                                    save();
                                }
                            }
                            if (callback != null) {
                                callback.accept(reported);
                            }
                        }
                    });
                }
            });
        } catch (Throwable failure) {
            restoreResets(oldResets);
            if (changed) {
                save();
            }
            if (callback != null) {
                callback.accept(Storage.DeleteResult.failed(0));
            }
        }
    }

    private void restoreResets(Map<String, Long> oldResets) {
        for (Map.Entry<String, Long> entry : oldResets.entrySet()) {
            SearchPoint point = points.get(entry.getKey());
            if (point != null && entry.getValue() != null) {
                point.setGlobalResetAt(entry.getValue().longValue());
            }
        }
    }

    protected void runOnMain(Runnable task) {
        if (task == null) {
            return;
        }
        try {
            Scheduler.run(task);
        } catch (Throwable failure) {
            plugin.getLogger().warning("主线程回调调度失败: " + failure.getMessage());
        }
    }

    /** 清除某个玩家的冷却 */
    public synchronized int resetPlayer(Player player, String tableName) {
        if (player == null) {
            return 0;
        }
        int count = 0;
        boolean all = tableName == null || tableName.equalsIgnoreCase("all");
        boolean pointsChanged = false;
        List<String> personalKeys = new ArrayList<String>();
        List<String> virtualGlobalKeys = new ArrayList<String>();
        List<String> physicalGlobalKeys = new ArrayList<String>();
        for (SearchPoint point : points.values()) {
            // 冷却只由主表决定。点位同时绑定 A、B 时，重置副表 B 不能清掉
            // 主表 A 的个人/全局冷却，否则玩家可以借重置副表提前搜刮 A。
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            personalKeys.add(point.key());
            clearFallback(player.getUniqueId(), point.key());
            clearFallback(GLOBAL_UUID, point.key());
            if (point.getGlobalResetAt() != 0L) {
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
            LootTable pointTable = plugin.getLootManager().getTable(point.getPrimaryTable());
            // 只有全服点才存在 GLOBAL_UUID 记录；个人点的记录在玩家名下，
            // 绝不能调用 removePoints 把其他玩家的个人冷却一起清掉。
            if (pointTable != null && pointTable.isGlobal()) {
                physicalGlobalKeys.add(point.key());
            }
        }
        for (Map.Entry<String, String> entry : new ArrayList<Map.Entry<String, String>>(points.virtualEntrySet())) {
            if (!all && !isPrimarySpec(entry.getValue(), tableName)) {
                continue;
            }
            personalKeys.add(entry.getKey());
            LootTable virtualTable = plugin.getLootManager().getTable(primaryTableOfSpec(entry.getValue()));
            // 个人虚拟点（CE/IA 自动绑定）只清当前玩家，绝不能 removePoints 清掉全服所有玩家。
            if (virtualTable != null && virtualTable.isGlobal()) {
                virtualGlobalKeys.add(entry.getKey());
            }
            clearFallback(player.getUniqueId(), entry.getKey());
            clearFallback(GLOBAL_UUID, entry.getKey());
        }
        // 10,000 个点逐个 DELETE 会让 /xrs reset 卡住主线程；改为一次批量删除。
        if (!personalKeys.isEmpty()) {
            count += removePlayerCooldownsQuietly(player.getUniqueId(), personalKeys, "清除玩家个人冷却");
        }
        // 虚拟点/物理全服点的全局记录都存在 GLOBAL_UUID。
        java.util.List<String> globalKeys = new ArrayList<String>(virtualGlobalKeys);
        globalKeys.addAll(physicalGlobalKeys);
        if (!globalKeys.isEmpty()) {
            count += removeCooldownsQuietly(globalKeys, "清除全服点位冷却");
        }
        // 没有点位内存变化时不需要重写 points.yml；存储删除已经独立完成。
        if (pointsChanged) {
            save();
        }
        return count;
    }

    /** 清除某个表所有玩家（含离线）的冷却 */
    public synchronized int resetTable(String tableName) {
        boolean all = tableName != null && tableName.equalsIgnoreCase("all");
        boolean pointsChanged = false;
        Set<String> keys = new HashSet<String>();
        for (SearchPoint point : points.values()) {
            // 与 resetPlayer 同理：副表没有独立冷却，不能清掉主表的记录。
            if (!all && !isPrimaryTable(point, tableName)) {
                continue;
            }
            keys.add(point.key());
            if (point.getGlobalResetAt() != 0L) {
                point.setGlobalResetAt(0L);
                pointsChanged = true;
            }
        }
        for (Map.Entry<String, String> entry : points.virtualEntrySet()) {
            if (all || isPrimarySpec(entry.getValue(), tableName)) {
                keys.add(entry.getKey());
                // 只清冷却，不解除 CE/IA 自动绑定的虚拟键；解绑只在删表或 /xrs unlink 时发生。
            }
        }
        int count = removeCooldownsQuietly(keys, "按表清除全服冷却");
        // 内存兜底也必须一并清除，否则数据库写入失败过的点会在 reset 后继续冷却。
        // 兜底已按 pointKey 分组：全表重置直接清空；指定表只删本次匹配到的点位分组，
        // 不再遍历全部兜底记录，也不会误删其他表/其他玩家的个人冷却。
        if (all) {
            fallbackClear();
        } else {
            for (String key : keys) {
                fallbackRemovePoint(key);
            }
        }
        if (pointsChanged) {
            save();
        }
        return count;
    }

    protected long maxResetMillis(Collection<String> tableNames) {
        long max = 0L;
        if (tableNames == null) {
            return max;
        }
        for (String name : tableNames) {
            LootTable table = plugin.getLootManager().getTable(name);
            if (table == null) {
                continue;
            }
            long reset = table.getResetMillis();
            if (reset < 0L) {
                return -1L;
            }
            if (reset > max) {
                max = reset;
            }
        }
        return max;
    }

    /** 多表 spec 的主表（第一张表）；规范化为空时返回 null。 */
    protected static String primaryTableOfSpec(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return null;
        }
        int comma = canonical.indexOf(',');
        return comma < 0 ? canonical : canonical.substring(0, comma);
    }

    /** 多表 spec 是否包含指定表（大小写不敏感）。 */
    protected static boolean specContainsTable(String spec, String table) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty() || table == null) {
            return false;
        }
        for (String name : canonical.split(",")) {
            if (name.equalsIgnoreCase(table)) {
                return true;
            }
        }
        return false;
    }

    /** 冷却/重置只认主表；副表不能单独清掉主表的冷却。 */
    protected static boolean isPrimarySpec(String spec, String tableName) {
        String primary = primaryTableOfSpec(spec);
        return primary != null && tableName != null && primary.equalsIgnoreCase(tableName);
    }

    /** 把 spec 里所有旧表名替换为新表名，返回规范化后的新 spec。 */
    protected static String replaceTableInSpec(String spec, String oldName, String newName) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return "";
        }
        StringBuilder builder = new StringBuilder(canonical.length() + 16);
        for (String part : canonical.split(",")) {
            String name = part.trim();
            if (name.isEmpty()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(name.equalsIgnoreCase(oldName) ? newName : name);
        }
        return SearchPoint.canonicalTable(builder.toString());
    }

    /** 从 spec 中移除指定表，返回规范化后的剩余 spec；没有剩余时为空串。 */
    protected static String removeTableFromSpec(String spec, String table) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty() || table == null) {
            return canonical;
        }
        StringBuilder builder = new StringBuilder(canonical.length());
        for (String part : canonical.split(",")) {
            String name = part.trim();
            if (name.isEmpty() || name.equalsIgnoreCase(table)) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append(',');
            }
            builder.append(name);
        }
        return SearchPoint.canonicalTable(builder.toString());
    }

    /** 虚拟点 spec 的所有表都存在才可用；任意一张缺失都清理整条映射。 */
    protected boolean allTablesExist(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return false;
        }
        for (String name : canonical.split(",")) {
            if (plugin.getLootManager().getTable(name) == null) {
                return false;
            }
        }
        return true;
    }

    /** 多表 spec 的最大冷却；任意一张一次性表都按永久保护。 */
    protected long maxResetMillisForSpec(String spec) {
        String canonical = SearchPoint.canonicalTable(spec);
        if (canonical.isEmpty()) {
            return 0L;
        }
        return maxResetMillis(java.util.Arrays.asList(canonical.split(",")));
    }

    /** 某张表是否是该点位的主表（冷却与重置以主表为准；权限/条件/费用逐表校验） */
    protected boolean isPrimaryTable(SearchPoint point, String tableName) {
        return point != null && tableName != null
                && point.getPrimaryTable() != null
                && point.getPrimaryTable().equalsIgnoreCase(tableName);
    }

    /** 指定点位是否有进行中的会话；用于拒绝会破坏会话结算的改绑/解绑。 */
    public boolean hasActiveSessionAt(String pointKey) {
        if (pointKey == null) {
            return false;
        }
        for (SearchSession session : sessions.values()) {
            try {
                if (session.getPoint() != null && pointKey.equals(session.getPoint().key())) {
                    return true;
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerDataLayer.java:1262", t);
                // 忽略单个会话异常，继续检查
            }
        }
        return false;
    }

    public boolean hasActiveSessionForTable(String tableName) {
        if (tableName == null || tableName.trim().isEmpty()) {
            return false;
        }
        for (SearchSession session : sessions.values()) {
            try {
                SearchPoint point = session.getPoint();
                if (point != null && containsTable(point, tableName)) {
                    return true;
                }
                // 点位可能在会话开始后被重载/改绑；会话自己持有的表才是真正会写冷却的表，
                // 只检查 point 当前绑定会漏掉这类窗口。
                LootTable sessionTable = session.getTable();
                if (sessionTable != null && sessionTable.getName().equalsIgnoreCase(tableName)) {
                    return true;
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchManagerDataLayer.java:1285", t);
                // 忽略单个会话异常，继续检查
            }
        }
        return false;
    }

    /** 点位是否绑定了某张表（支持多表） */
    public boolean containsTable(SearchPoint point, String tableName) {
        if (point == null || tableName == null) {
            return false;
        }
        for (String name : point.getTableNames()) {
            if (name.equalsIgnoreCase(tableName)) {
                return true;
            }
        }
        return false;
    }
}
