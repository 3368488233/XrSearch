package com.xrsearch.storage;

import com.xrsearch.compat.ServerThreads;

import java.io.File;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * 领奖/扣费写前日志（WAL，P0-01/P0-02）。
 * <p>
 * 状态机：BEGIN（已持久化占位与唯一 operationId）→ WITHDRAWING（持久化扣费前余额快照，
 * 即将/已经进入扣费；恢复到 WITHDRAWING 时不得凭共享余额相等推断未扣费，无 provider
 * 按 operationId 回执一律保留未决进入人工队列）→ PAID（扣费回执成功）→ AWARDED（首件
 * 奖励可见前已持久化）→ COMMITTED（冷却与一次性标记已提交）；任何未发奖的未决记录只有
 * 在 provider 明确未扣费或管理员确认未扣费后才回滚为 ROLLED_BACK。退款专用链：
 * WITHDRAWING/PAID → REFUNDING（调用 Vault.deposit 前必须持久化的初始退款意图，附退款前
 * 余额快照；唯一初始退款权门槛）→ REFUND_RETRYING（唯一一次重试 deposit 前原子落盘的
 * 消费状态，只能由 REFUNDING 进入；进入后永不再自动或人工重试 deposit，只能按 provider
 * 回执或 confirm-credited 补写终态）→ REFUNDED（退款成功终态，只按 provider 回执或管理员
 * 确认到账补写，永不重复加款）。
 * <p>
 * 线程模型：构造器只投递加载任务，不在调用线程读盘；所有读取、追加、force、压缩与原子
 * move 都只在本实例独占的单线程 I/O 执行器执行。同步公开方法仅供恢复线程/后台线程/测试
 * 使用，在服务器主线程或区域线程调用会立即抛 {@link IllegalStateException}；游戏热路径
 * 必须使用存储层的异步 WAL fence 并在回调后回到玩家区域线程。
 */
public final class ClaimJournal {

    /**
     * 领奖/退款 WAL 状态。前 6 个枚举常量保持原有声明顺序（旧日志按 name 解析，顺序不做持久化依赖）。
     * <ul>
     *   <li>REFUNDING（P0-01）：管理员或恢复线程在调用 Vault.deposit 之前必须先持久化该意图，
     *       并记录退款前余额快照；它是“唯一退款权”的持久化凭证，只有把 WITHDRAWING/PAID
     *       原子转为 REFUNDING 的那个线程可以调用 deposit。</li>
     *   <li>REFUND_RETRYING（P0-01 r9）：唯一一次人工/provider 重试 deposit 前必须原子落盘的
     *       消费状态；REFUNDING→REFUND_RETRYING 转换成功是调用重试 deposit 的必要条件，之后
     *       任何重复 confirm-not-credited、恢复或重启都不得再次 deposit，只能等待可信回执或
     *       confirm-credited 补写 REFUNDED。</li>
     *   <li>REFUNDED（P0-01）：退款成功后的终态；之后任何重试/恢复都只能核对后补写，不得再次加款。</li>
     * </ul>
     */
    public enum State { BEGIN, WITHDRAWING, PAID, AWARDED, COMMITTED, ROLLED_BACK, REFUNDING, REFUNDED, REFUND_RETRYING }

    public static final class ClaimRecord {
        public final String operationId;
        public final UUID owner;
        public final String pointKey;
        public final long lootTime;
        public final double cost;
        /** 扣费前余额快照（operationId 经济账本字段）；旧日志/未知余额为 NaN。 */
        public final double balanceBefore;
        /** 退款前余额快照（P0-01，REFUNDING/REFUNDED 记录的对账证据）；旧日志/未知为 NaN。 */
        public final double balanceBeforeRefund;
        public final State state;

        ClaimRecord(String operationId, UUID owner, String pointKey, long lootTime,
                    double cost, State state) {
            this(operationId, owner, pointKey, lootTime, cost, Double.NaN, Double.NaN, state);
        }

        ClaimRecord(String operationId, UUID owner, String pointKey, long lootTime,
                    double cost, double balanceBefore, State state) {
            this(operationId, owner, pointKey, lootTime, cost, balanceBefore, Double.NaN, state);
        }

        ClaimRecord(String operationId, UUID owner, String pointKey, long lootTime,
                    double cost, double balanceBefore, double balanceBeforeRefund, State state) {
            this.operationId = operationId;
            this.owner = owner;
            this.pointKey = pointKey;
            this.lootTime = lootTime;
            this.cost = cost;
            this.balanceBefore = balanceBefore;
            this.balanceBeforeRefund = balanceBeforeRefund;
            this.state = state;
        }
    }

    private final File file;
    private final Logger logger;
    private final Consumer<String> ioHook;
    private final ExecutorService io;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Map<String, ClaimRecord> latest = new LinkedHashMap<String, ClaimRecord>();
    /** 仅由单线程 I/O 执行器读写。 */
    private int appends = 0;

    public ClaimJournal(File file, Logger logger) {
        this(file, logger, null);
    }

    /** 测试注入入口：每个文件操作前在同一专用 I/O 线程回调（可延迟/抛错模拟磁盘故障）。 */
    ClaimJournal(File file, Logger logger, Consumer<String> ioHook) {
        this.file = file;
        this.logger = logger;
        this.ioHook = ioHook;
        this.io = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "XrSearch-ClaimJournal-IO-1");
                thread.setDaemon(true);
                return thread;
            }
        });
        if (file != null) {
            submitInit();
        }
    }

    private void submitInit() {
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    reloadInternal();
                }
            });
        } catch (RejectedExecutionException rejected) {
            warn("无法调度领奖 WAL 初始加载: " + rejected.getMessage());
        }
    }

    private boolean isIoThread() {
        return Thread.currentThread().getName().startsWith("XrSearch-ClaimJournal-IO");
    }

    private <T> T callSync(String action, Callable<T> work, T failureValue) {
        if (isIoThread()) {
            try {
                return work.call();
            } catch (Throwable failure) {
                warn(action + "失败: " + failure.getMessage());
                return failureValue;
            }
        }
        ServerThreads.requireOffServerThread("ClaimJournal " + action);
        if (closed.get()) {
            return failureValue;
        }
        try {
            Future<T> future = io.submit(work);
            return future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failureValue;
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            warn(action + "失败: " + cause.getMessage());
            return failureValue;
        } catch (Throwable failure) {
            warn(action + "失败: " + failure.getMessage());
            return failureValue;
        }
    }

    private void submitAsync(final String action, final Callable<Boolean> work,
                             final Consumer<Boolean> callback) {
        if (closed.get()) {
            notifyCallback(callback, false);
            return;
        }
        try {
            io.execute(new Runnable() {
                @Override
                public void run() {
                    boolean ok = false;
                    try {
                        Boolean result = work.call();
                        ok = result != null && result.booleanValue();
                    } catch (Throwable failure) {
                        warn(action + "失败: " + failure.getMessage());
                        ok = false;
                    }
                    notifyCallback(callback, ok);
                }
            });
        } catch (RejectedExecutionException rejected) {
            warn(action + "调度失败: " + rejected.getMessage());
            notifyCallback(callback, false);
        }
    }

    private static void notifyCallback(Consumer<Boolean> callback, boolean ok) {
        if (callback == null) {
            return;
        }
        try {
            callback.accept(Boolean.valueOf(ok));
        } catch (Throwable failure) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/ClaimJournal.java:notifyCallback", failure);
        }
    }

    private void reloadInternal() {
        latest.clear();
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            hook("reload:read");
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                ClaimRecord record = parse(line);
                if (record != null) {
                    latest.put(record.operationId, record);
                }
            }
            // 已终态记录在恢复完成后压缩掉，避免日志无限增长。
            compactInternal();
        } catch (Throwable failure) {
            warn("读取领奖 WAL 失败: " + failure.getMessage());
        }
    }

    private boolean doBegin(String operationId, UUID owner, String pointKey,
                            long lootTime, double cost) {
        if (operationId == null || owner == null || pointKey == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing != null) {
            return existing.state != State.ROLLED_BACK && existing.state != State.REFUNDED;
        }
        return appendInternal(new ClaimRecord(operationId, owner, pointKey, lootTime, cost, State.BEGIN));
    }

    private boolean doMark(String operationId, State state) {
        if (operationId == null || state == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state == State.COMMITTED
                || existing.state == State.ROLLED_BACK
                || existing.state == State.REFUNDING
                || existing.state == State.REFUND_RETRYING
                || existing.state == State.REFUNDED) {
            return existing != null && existing.state == State.COMMITTED;
        }
        if (state == State.REFUNDING || state == State.REFUND_RETRYING
                || state == State.REFUNDED) {
            // 退款链状态只能通过专用原子方法推进，禁止通用 mark 旁路。
            return false;
        }
        if (state.ordinal() < existing.state.ordinal() && state != State.ROLLED_BACK) {
            return true;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, existing.balanceBefore,
                existing.balanceBeforeRefund, state);
        return appendInternal(next);
    }

    /**
     * 进入扣费状态时持久化扣费前余额快照（operationId 账本）。仅允许从 BEGIN/更早状态推进；
     * 已处于 WITHDRAWING/PAID 等后续状态时保持幂等，不覆盖已记录的快照。
     */
    private boolean doMarkWithdrawing(String operationId, double balanceBefore) {
        if (operationId == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state == State.COMMITTED
                || existing.state == State.ROLLED_BACK) {
            return existing != null && existing.state == State.COMMITTED;
        }
        if (existing.state == State.REFUNDING || existing.state == State.REFUND_RETRYING
                || existing.state == State.REFUNDED) {
            return false;
        }
        if (existing.state.ordinal() > State.WITHDRAWING.ordinal()) {
            return true;
        }
        double snapshot = existing.state == State.WITHDRAWING && !Double.isNaN(existing.balanceBefore)
                ? existing.balanceBefore : balanceBefore;
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, snapshot, existing.balanceBeforeRefund,
                State.WITHDRAWING);
        return appendInternal(next);
    }

    /**
     * P0-01：人工退款/恢复退款的持久化 intent。仅当记录当前处于 WITHDRAWING/PAID 时成功，
     * 并同时写入退款前余额快照（未知为 NaN）。这是“唯一退款权”的门槛：并发调用中只有一个
     * 线程能把状态推进到 REFUNDING，其余线程（已是 REFUNDING/REFUNDED 或其它状态）一律返回 false，
     * 绝不允许各自调用 Vault.deposit。
     */
    private boolean doMarkRefunding(String operationId, double balanceBeforeRefund) {
        if (operationId == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null) {
            return false;
        }
        if (existing.state != State.WITHDRAWING && existing.state != State.PAID) {
            return false;
        }
        double snapshot = !Double.isNaN(existing.balanceBeforeRefund)
                ? existing.balanceBeforeRefund : balanceBeforeRefund;
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, existing.balanceBefore, snapshot, State.REFUNDING);
        return appendInternal(next);
    }

    /**
     * P0-01 r9：唯一一次重试 deposit 的原子消费状态。仅允许从 REFUNDING 推进到
     * REFUND_RETRYING 并立即 force 落盘；已是 REFUND_RETRYING/REFUNDED 或其它状态一律
     * 返回 false，确保并发与重复确认中只有一个调用方获得重试权，且转换返回 true 之前
     * 调用方绝不能调用 Vault.deposit。
     */
    private boolean doMarkRefundRetrying(String operationId) {
        if (operationId == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state != State.REFUNDING) {
            return false;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, existing.balanceBefore,
                existing.balanceBeforeRefund, State.REFUND_RETRYING);
        return appendInternal(next);
    }

    /**
     * P0-01：退款成功后的终态落盘。允许从 REFUNDING/REFUND_RETRYING 推进；已是 REFUNDED 时
     * 幂等返回 true（用于重启恢复后确认终态），其它状态一律拒绝。
     */
    private boolean doMarkRefunded(String operationId) {
        if (operationId == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null) {
            return false;
        }
        if (existing.state == State.REFUNDED) {
            return true;
        }
        if (existing.state != State.REFUNDING && existing.state != State.REFUND_RETRYING) {
            return false;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, existing.balanceBefore,
                existing.balanceBeforeRefund, State.REFUNDED);
        return appendInternal(next);
    }

    private boolean doCommit(String operationId, long lootTime) {
        if (operationId == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state == State.ROLLED_BACK
                || existing.state == State.REFUNDING
                || existing.state == State.REFUND_RETRYING
                || existing.state == State.REFUNDED) {
            return false;
        }
        if (existing.state == State.COMMITTED) {
            return true;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                lootTime, existing.cost, existing.balanceBefore,
                existing.balanceBeforeRefund, State.COMMITTED);
        return appendInternal(next);
    }

    private boolean doRollback(String operationId) {
        if (operationId == null) {
            return true;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing == null) {
            return true;
        }
        if (existing.state == State.COMMITTED) {
            return false;
        }
        if (existing.state == State.ROLLED_BACK) {
            return true;
        }
        if (existing.state == State.REFUNDING || existing.state == State.REFUND_RETRYING) {
            // 已持久化退款意图/人工重试消费状态：不允许用“核销/回滚”丢弃退款中状态，只能按退款结果推进到 REFUNDED。
            return false;
        }
        if (existing.state == State.REFUNDED) {
            // 退款终态不可回滚为“未退款”语义。
            return false;
        }
        return appendInternal(new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, existing.balanceBefore,
                existing.balanceBeforeRefund, State.ROLLED_BACK));
    }

    private List<ClaimRecord> doPending() {
        List<ClaimRecord> result = new ArrayList<ClaimRecord>();
        for (ClaimRecord record : latest.values()) {
            if (record.state != State.COMMITTED && record.state != State.ROLLED_BACK
                    && record.state != State.REFUNDED) {
                result.add(record);
            }
        }
        return result;
    }

    private ClaimRecord doFind(String operationId) {
        return operationId == null ? null : latest.get(operationId);
    }

    // ------------------------------------------------------------------
    // 同步 API：仅后台/恢复/测试线程可用；服务器主线程/区域线程 fail-fast。
    // ------------------------------------------------------------------

    public boolean begin(String operationId, UUID owner, String pointKey,
                         long lootTime, double cost) {
        final String op = operationId;
        final UUID ownerId = owner;
        final String key = pointKey;
        final long time = lootTime;
        final double price = cost;
        return callSync("同步 begin", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doBegin(op, ownerId, key, time, price));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public boolean mark(String operationId, State state) {
        final String op = operationId;
        final State next = state;
        return callSync("同步 mark", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMark(op, next));
            }
        }, Boolean.FALSE).booleanValue();
    }

    /** 同步进入 WITHDRAWING 并持久化扣费前余额快照；仅后台/恢复/测试线程调用。 */
    public boolean markWithdrawing(String operationId, final double balanceBefore) {
        final String op = operationId;
        final double snapshot = balanceBefore;
        return callSync("同步 mark WITHDRAWING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkWithdrawing(op, snapshot));
            }
        }, Boolean.FALSE).booleanValue();
    }

    /**
     * P0-01：同步持久化 REFUNDING 意图（带退款前余额快照）。只有返回 true 的调用方获得唯一退款权；
     * 仅后台/恢复/测试线程调用。
     */
    public boolean markRefunding(String operationId, final double balanceBeforeRefund) {
        final String op = operationId;
        final double snapshot = balanceBeforeRefund;
        return callSync("同步 mark REFUNDING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefunding(op, snapshot));
            }
        }, Boolean.FALSE).booleanValue();
    }

    /**
     * P0-01 r9：同步原子消费唯一一次重试权（REFUNDING→REFUND_RETRYING），成功返回前已 force 落盘；
     * 仅后台/恢复/测试线程调用。返回 false 时调用方绝不能调用 Vault.deposit。
     */
    public boolean markRefundRetrying(String operationId) {
        final String op = operationId;
        return callSync("同步 mark REFUND_RETRYING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefundRetrying(op));
            }
        }, Boolean.FALSE).booleanValue();
    }

    /** P0-01：同步写入 REFUNDED 终态（允许 REFUNDING/REFUND_RETRYING）；仅后台/恢复/测试线程调用。 */
    public boolean markRefunded(String operationId) {
        final String op = operationId;
        return callSync("同步 mark REFUNDED", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefunded(op));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public boolean commit(String operationId, long lootTime) {
        final String op = operationId;
        final long time = lootTime;
        return callSync("同步 commit", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doCommit(op, time));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public boolean rollback(String operationId) {
        final String op = operationId;
        return callSync("同步 rollback", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doRollback(op));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public List<ClaimRecord> pending() {
        List<ClaimRecord> result = callSync("读取未决记录", new Callable<List<ClaimRecord>>() {
            @Override
            public List<ClaimRecord> call() {
                return doPending();
            }
        }, new ArrayList<ClaimRecord>());
        return result == null ? new ArrayList<ClaimRecord>() : result;
    }

    public ClaimRecord find(String operationId) {
        final String op = operationId;
        return callSync("读取记录", new Callable<ClaimRecord>() {
            @Override
            public ClaimRecord call() {
                return doFind(op);
            }
        }, null);
    }

    public int pendingCount() {
        return pending().size();
    }

    public void compact() {
        callSync("压缩", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                compactInternal();
                return Boolean.TRUE;
            }
        }, Boolean.FALSE);
    }

    // ------------------------------------------------------------------
    // 异步 API：调用线程只投递，实际读写在专用 I/O 线程，回调也在该线程。
    // ------------------------------------------------------------------

    public void beginAsync(final String operationId, final UUID owner, final String pointKey,
                           final long lootTime, final double cost, final Consumer<Boolean> callback) {
        submitAsync("异步 begin", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doBegin(operationId, owner, pointKey, lootTime, cost));
            }
        }, callback);
    }

    public void markAsync(final String operationId, final State state, final Consumer<Boolean> callback) {
        submitAsync("异步 mark", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMark(operationId, state));
            }
        }, callback);
    }

    /** 异步进入 WITHDRAWING 并持久化扣费前余额快照；回调和文件操作均在专用 IO 线程。 */
    public void markWithdrawingAsync(final String operationId, final double balanceBefore,
                                     final Consumer<Boolean> callback) {
        submitAsync("异步 mark WITHDRAWING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkWithdrawing(operationId, balanceBefore));
            }
        }, callback);
    }

    /** P0-01：异步持久化 REFUNDING 意图，回调在专用 IO 线程。 */
    public void markRefundingAsync(final String operationId, final double balanceBeforeRefund,
                                   final Consumer<Boolean> callback) {
        submitAsync("异步 mark REFUNDING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefunding(operationId, balanceBeforeRefund));
            }
        }, callback);
    }

    /** P0-01 r9：异步原子消费唯一一次重试权（REFUNDING→REFUND_RETRYING），回调在专用 IO 线程。 */
    public void markRefundRetryingAsync(final String operationId, final Consumer<Boolean> callback) {
        submitAsync("异步 mark REFUND_RETRYING", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefundRetrying(operationId));
            }
        }, callback);
    }

    /** P0-01：异步写入 REFUNDED 终态（允许 REFUNDING/REFUND_RETRYING），回调在专用 IO 线程。 */
    public void markRefundedAsync(final String operationId, final Consumer<Boolean> callback) {
        submitAsync("异步 mark REFUNDED", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doMarkRefunded(operationId));
            }
        }, callback);
    }

    public void commitAsync(final String operationId, final long lootTime,
                            final Consumer<Boolean> callback) {
        submitAsync("异步 commit", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doCommit(operationId, lootTime));
            }
        }, callback);
    }

    public void rollbackAsync(final String operationId, final Consumer<Boolean> callback) {
        submitAsync("异步 rollback", new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(doRollback(operationId));
            }
        }, callback);
    }

    /** 关闭执行器：排队中的 WAL 任务继续完成；服务器线程只发起 shutdown 不等待。 */
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        io.shutdown();
        if (!isIoThread() && !ServerThreads.isServerThread()) {
            try {
                io.awaitTermination(5L, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void compactInternal() {
        if (file == null) {
            return;
        }
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory()) {
                parent.mkdirs();
            }
            StringBuilder builder = new StringBuilder();
            for (ClaimRecord record : latest.values()) {
                if (record.state == State.COMMITTED || record.state == State.ROLLED_BACK
                        || record.state == State.REFUNDED) {
                    continue;
                }
                builder.append(encode(record)).append('\n');
            }
            hook("compact");
            File temp = new File(parent, file.getName() + ".tmp");
            Files.write(temp.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            appends = latest.size();
        } catch (Throwable failure) {
            warn("压缩领奖 WAL 失败: " + failure.getMessage());
        }
    }

    private boolean appendInternal(ClaimRecord record) {
        try {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                warn("无法创建领奖 WAL 目录: " + parent.getAbsolutePath());
                return false;
            }
            hook("append:" + record.state.name());
            byte[] bytes = (encode(record) + "\n").getBytes(StandardCharsets.UTF_8);
            FileChannel channel = FileChannel.open(
                    file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
            try {
                channel.write(ByteBuffer.wrap(bytes));
                channel.force(true);
            } finally {
                channel.close();
            }
            latest.put(record.operationId, record);
            appends++;
            if (appends > 512) {
                compactInternal();
            }
            return true;
        } catch (Throwable failure) {
            warn("追加领奖 WAL 失败: " + failure.getMessage());
            return false;
        }
    }

    private void hook(String operation) {
        if (ioHook == null) {
            return;
        }
        try {
            ioHook.accept(operation);
        } catch (RuntimeException failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String encode(ClaimRecord record) {
        try {
            String base = record.operationId + "\t" + record.owner + "\t"
                    + URLEncoder.encode(record.pointKey, "UTF-8")
                    + "\t" + record.lootTime + "\t" + record.cost + "\t" + record.state.name();
            // 新账本字段仅在已知余额快照时追加，旧版本解析器仍可读取 6 列记录；
            // 第 8 列（退款前余额快照）存在时必须同时写出第 7 列（未知写 NaN），保持列位稳定。
            if (!Double.isNaN(record.balanceBeforeRefund)) {
                return base + "\t" + record.balanceBefore + "\t" + record.balanceBeforeRefund;
            }
            return Double.isNaN(record.balanceBefore) ? base
                    : base + "\t" + record.balanceBefore;
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ClaimRecord parse(String line) {
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        String[] parts = line.split("\t");
        if (parts.length < 6 || parts.length > 8) {
            return null;
        }
        try {
            String operationId = parts[0];
            if (operationId.isEmpty() || operationId.length() > 96) {
                return null;
            }
            UUID owner = UUID.fromString(parts[1]);
            String pointKey = URLDecoder.decode(parts[2], "UTF-8");
            long lootTime = Long.parseLong(parts[3]);
            double cost = Double.parseDouble(parts[4]);
            State state = State.valueOf(parts[5]);
            double balanceBefore = parts.length >= 7 ? Double.parseDouble(parts[6]) : Double.NaN;
            double balanceBeforeRefund = parts.length == 8 ? Double.parseDouble(parts[7]) : Double.NaN;
            return new ClaimRecord(operationId, owner, pointKey, lootTime, cost,
                    balanceBefore, balanceBeforeRefund, state);
        } catch (Throwable malformed) {
            return null;
        }
    }

    private void warn(String message) {
        if (logger != null) {
            logger.warning(message);
        }
    }
}
