package com.xrsearch.storage;

import java.util.Collection;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * 数据存储接口。
 * <p>
 * 插件只依赖这个接口，具体用 YAML 还是 MySQL 由 config.yml 决定。
 * 存储的内容很简单：某个玩家在某个搜刮点最后一次搜刮的时间戳。
 */
public interface Storage {

    /**
     * 读取失败哨兵值。数据库故障时必须失败关闭，绝不能返回 0 让玩家绕过冷却。
     * 正常的“没有记录”仍然是 0。
     */
    long ERROR = Long.MIN_VALUE;

    /** 初始化（建立连接 / 加载文件） */
    void init();

    /** 关闭并保存 */
    void close();

    /** 取某个玩家在某个搜刮点的最后搜刮时间，没有则返回 0；读取失败返回 {@link #ERROR} */
    long getLastLoot(UUID uuid, String pointKey);

    /**
     * 记录某个玩家在某个搜刮点的最后搜刮时间。
     *
     * @return 是否成功写入；失败时调用方需要在内存里保留一份短期冷却，避免数据库故障期间无限刷取
     */
    boolean setLastLoot(UUID uuid, String pointKey, long time);

    /**
     * 异步读取某个玩家在某个搜刮点的最后搜刮时间。
     * <p>
     * 默认实现直接委托同步版本后回调，适合纯内存实现（YAML）；
     * SQL 实现必须在调度器异步线程执行并在完成后回调，避免阻塞主线程/区域线程。
     * 接口新增方法保留 default 实现以兼容外部自定义 Storage。
     */
    default void getLastLootAsync(UUID uuid, String pointKey, Consumer<Long> callback) {
        if (callback == null) {
            return;
        }
        long value;
        try {
            value = getLastLoot(uuid, pointKey);
        } catch (Throwable exception) {
            value = ERROR;
        }
        callback.accept(value);
    }

    /**
     * 异步写入某个玩家在某个搜刮点的最后搜刮时间。
     * 默认实现直接委托同步版本后回调，适合纯内存实现（YAML）；
     * SQL 实现应进入写合并队列并由后台批量提交。
     */
    default void setLastLootAsync(UUID uuid, String pointKey, long time, Consumer<Boolean> callback) {
        if (callback == null) {
            return;
        }
        boolean ok;
        try {
            ok = setLastLoot(uuid, pointKey, time);
        } catch (Throwable exception) {
            ok = false;
        }
        callback.accept(ok);
    }

    /**
     * 同步读取入口：仅供命令/查询等非搜刮热路径调用（例如 remaining/isOnCooldown 对外方法）。
     * 搜刮热路径必须使用 {@link #getLastLootAsync}，避免在主线程/区域线程阻塞 JDBC。
     */
    default long readLastLootSync(UUID uuid, String pointKey) {
        return getLastLoot(uuid, pointKey);
    }


    /**
     * 是否支持跨服务器原子占位。SQL 存储返回 true；单机 YAML 返回 false（仅靠 JVM 点位锁）。
     * 新方法均提供 default 实现，外部自定义 Storage 无需改动即可编译。
     */
    default boolean supportsCrossServerReservations() {
        return false;
    }

    /** 当前实例标识，写入占位记录用于崩溃恢复排查。 */
    default String serverId() {
        return "local";
    }

    /**
     * 奖励发放前原子占位：同一个 (owner, pointKey) 在 ttlMillis 内只允许一个 operationId 成功。
     * SQL 实现在数据库事务中完成；失败必须回调 false（失败关闭），不得在主线程直接阻塞 JDBC。
     */
    default void tryReserveAsync(UUID owner, String pointKey, String serverId,
                                 String operationId, long now, long ttlMillis,
                                 Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(true);
        }
    }

    /** 释放尚未结算的占位（取消/失败时调用），仅删除 operationId 匹配的占位，避免误删新操作。 */
    default void releaseReservationAsync(UUID owner, String pointKey, String operationId) {
        // 单机/自定义实现无需跨服占位，默认空操作
    }

    /**
     * 原子提交冷却记录并清理占位：SQL 批量写入成功后再删除占位；失败时占位保留到过期，防止重复领奖。
     * 默认实现退化为 setLastLootAsync + releaseReservationAsync。
     */
    default void commitLootAsync(UUID owner, String pointKey, long time, String operationId,
                                 Consumer<Boolean> callback) {
        setLastLootAsync(owner, pointKey, time, new Consumer<Boolean>() {
            @Override
            public void accept(Boolean ok) {
                if (Boolean.TRUE.equals(ok) && operationId != null) {
                    releaseReservationAsync(owner, pointKey, operationId);
                }
                if (callback != null) {
                    callback.accept(Boolean.TRUE.equals(ok));
                }
            }
        });
    }

    /**
     * 领奖/扣费写前日志（P0-03）。默认实现无持久日志并直接成功，兼容外部 Storage；
     * YAML/SQL 实现将记录 force 到磁盘，崩溃恢复由 {@link #pendingClaims()} 驱动。
     */
    default void beginClaimAsync(String operationId, UUID owner, String pointKey, long lootTime,
                                 double cost, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    default void markClaimWithdrawingAsync(String operationId, Consumer<Boolean> callback) {
        markClaimWithdrawingAsync(operationId, Double.NaN, callback);
    }

    /**
     * P0-02 operationId 经济账本：进入 WITHDRAWING 时同时持久化扣费前余额快照。
     * 恢复线程据此区分崩溃前未扣费（直接回滚）与已扣费（确认退款后回滚）。
     */
    default void markClaimWithdrawingAsync(String operationId, double balanceBefore,
                                           Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    default void markClaimPaidAsync(String operationId, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    default void markClaimAwardedAsync(String operationId, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /**
     * P0-01：人工对账/恢复退款前先持久化 REFUNDING 意图（带退款前余额快照）。
     * 只有返回 true 的调用方获得唯一退款权；默认实现无持久日志直接成功，兼容外部 Storage。
     */
    default void markClaimRefundingAsync(String operationId, double balanceBeforeRefund,
                                         Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /**
     * P0-01 r9：唯一一次重试 deposit 前原子消费重试权（REFUNDING→REFUND_RETRYING）。
     * 只有返回 true 的调用方可以调用 Vault.deposit；默认实现无持久日志直接成功，兼容外部 Storage。
     */
    default void markClaimRefundRetryingAsync(String operationId, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /** r10：异步带旧 attempt 校验的新显式授权（进入 attempt+1 的 REFUND_RETRYING）。 */
    default void markClaimRefundRetryingAsync(String operationId, int expectedAttempt,
                                              Consumer<Boolean> callback) {
        markClaimRefundRetryingAsync(operationId, callback);
    }

    /** r10：异步记录人工重试明确 DEPOSIT_FAILED 结果类别（保持同一 attempt）。 */
    default void markClaimRefundRetryFailedAsync(String operationId, int expectedAttempt,
                                                 Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /** r10：异步记录人工重试 UNKNOWN/终态写失败结果类别（保持同一 attempt）。 */
    default void markClaimRefundRetryUnknownAsync(String operationId, int expectedAttempt,
                                                  Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /** P0-01：退款成功后写入 REFUNDED 终态（允许 REFUNDING/REFUND_RETRYING）。 */
    default void markClaimRefundedAsync(String operationId, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    default void commitClaimAsync(String operationId, long lootTime, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    default void rollbackClaimAsync(String operationId, Consumer<Boolean> callback) {
        if (callback != null) {
            callback.accept(Boolean.TRUE);
        }
    }

    /**
     * P0-03/P0-01 同步 WAL 入口：仅供启动恢复、后台线程与测试调用；服务器主线程/区域线程
     * 必须使用对应的异步入口并等待 WAL 回调 fense，同步实现在服务器线程直接失败关闭。
     * YAML 与 SQL 实现的真实文件读写只发生在 ClaimJournal 专用单线程 I/O 执行器。
     */
    default boolean beginClaimNow(String operationId, UUID owner, String pointKey, long lootTime, double cost) {
        return true;
    }

    default boolean markClaimWithdrawingNow(String operationId) {
        return markClaimWithdrawingNow(operationId, Double.NaN);
    }

    /** 同步版本：进入 WITHDRAWING 并持久化扣费前余额快照；服务器线程必须失败关闭。 */
    default boolean markClaimWithdrawingNow(String operationId, double balanceBefore) {
        return true;
    }

    default boolean markClaimPaidNow(String operationId) {
        return true;
    }

    default boolean markClaimAwardedNow(String operationId) {
        return true;
    }

    /** P0-01 同步入口：持久化 REFUNDING 意图并取得唯一退款权；服务器线程必须失败关闭。 */
    default boolean markClaimRefundingNow(String operationId, double balanceBeforeRefund) {
        return true;
    }

    /** P0-01 r9 同步入口：原子消费唯一一次重试权；服务器线程必须失败关闭。 */
    default boolean markClaimRefundRetryingNow(String operationId) {
        return true;
    }

    /** r10 同步入口：带旧 attempt 校验的新显式授权（进入 attempt+1 的 REFUND_RETRYING）。 */
    default boolean markClaimRefundRetryingNow(String operationId, int expectedAttempt) {
        return markClaimRefundRetryingNow(operationId);
    }

    /** r10 同步入口：记录人工重试明确 DEPOSIT_FAILED 结果类别；服务器线程必须失败关闭。 */
    default boolean markClaimRefundRetryFailedNow(String operationId, int expectedAttempt) {
        return true;
    }

    /** r10 同步入口：记录人工重试 UNKNOWN/终态写失败结果类别；服务器线程必须失败关闭。 */
    default boolean markClaimRefundRetryUnknownNow(String operationId, int expectedAttempt) {
        return true;
    }

    /** P0-01 同步入口：写入 REFUNDED 终态（允许 REFUNDING/REFUND_RETRYING）；服务器线程必须失败关闭。 */
    default boolean markClaimRefundedNow(String operationId) {
        return true;
    }

    default boolean commitClaimNow(String operationId, long lootTime) {
        return true;
    }

    default boolean rollbackClaimNow(String operationId) {
        return true;
    }

    /** 尚未提交/回滚的领奖操作；默认无持久 WAL。 */
    default java.util.List<ClaimJournal.ClaimRecord> pendingClaims() {
        return java.util.Collections.emptyList();
    }

    /** 清理启动/运行期残留的过期占位；graceMillis 内的记录先保留，避免误删正在结算的操作。 */
    default void cleanupExpiredReservationsAsync(long now, long graceMillis) {
        // 默认无占位表
    }

    /** 该存储的冷却读取/写入是否天然异步（SQL 为 true；纯内存 YAML 为 false）。 */
    default boolean isCooldownAsync() {
        return false;
    }

    /** 删除某个玩家在某个搜刮点的记录 */
    void remove(UUID uuid, String pointKey);

    /** 批量删除某个玩家在一组点位上的记录，返回实际删除条数 */
    int remove(UUID uuid, Collection<String> pointKeys);

    /** 删除所有玩家在指定点位集合上的记录（用于按表重置全服冷却） */
    int removePoints(Collection<String> pointKeys);

    /** 清空全部记录，返回实际删除条数 */
    int clearAll();

    /**
     * 清理早于指定时间戳的记录，返回清理条数。
     * 调用方必须先把仍可能处于永久/超长冷却的点位键放进 preserveKeys，
     * 避免“清理过期数据”把一次性冷却误删，导致永久点位重新可搜。
     */
    int clean(long before, Collection<String> preserveKeys);

    /** 不允许保留键时的快捷清理；等同 preserveKeys 为空。 */
    default int clean(long before) {
        return clean(before, java.util.Collections.<String>emptySet());
    }

    /** 删除/清理结果：成功必须表示全量操作完成，不能用部分计数伪装成功（P1-05）。 */
    final class DeleteResult {
        public final boolean success;
        public final int affected;

        public DeleteResult(boolean success, int affected) {
            this.success = success;
            this.affected = affected;
        }

        public static DeleteResult ok(int affected) {
            return new DeleteResult(true, affected);
        }

        public static DeleteResult failed(int affected) {
            return new DeleteResult(false, affected);
        }
    }

    /** 带显式成功/失败结果的单条删除；默认实现委托旧 API 以兼容外部 Storage。 */
    default DeleteResult removeChecked(UUID uuid, String pointKey) {
        try {
            remove(uuid, pointKey);
            return DeleteResult.ok(1);
        } catch (Throwable failure) {
            return DeleteResult.failed(0);
        }
    }

    /** 带显式成功/失败结果的玩家批量删除。 */
    default DeleteResult removeChecked(UUID uuid, Collection<String> pointKeys) {
        try {
            return DeleteResult.ok(remove(uuid, pointKeys));
        } catch (Throwable failure) {
            return DeleteResult.failed(0);
        }
    }

    /** 带显式成功/失败结果的点位批量删除。 */
    default DeleteResult removePointsChecked(Collection<String> pointKeys) {
        try {
            return DeleteResult.ok(removePoints(pointKeys));
        } catch (Throwable failure) {
            return DeleteResult.failed(0);
        }
    }

    /** 带显式成功/失败结果的清空。 */
    default DeleteResult clearAllChecked() {
        try {
            return DeleteResult.ok(clearAll());
        } catch (Throwable failure) {
            return DeleteResult.failed(0);
        }
    }

    /** 带显式成功/失败结果的过期清理。 */
    default DeleteResult cleanChecked(long before, Collection<String> preserveKeys) {
        try {
            return DeleteResult.ok(clean(before, preserveKeys));
        } catch (Throwable failure) {
            return DeleteResult.failed(0);
        }
    }

    /** 立即保存 */
    void save();

    /** 存储类型名称 */
    String name();
}
