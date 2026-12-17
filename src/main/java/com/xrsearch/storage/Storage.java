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

    /** 立即保存 */
    void save();

    /** 存储类型名称 */
    String name();
}
