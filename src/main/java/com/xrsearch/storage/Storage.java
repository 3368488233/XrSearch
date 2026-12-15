package com.xrsearch.storage;

import java.util.Collection;
import java.util.UUID;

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
