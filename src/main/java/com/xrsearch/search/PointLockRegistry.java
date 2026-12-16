package com.xrsearch.search;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 点位锁表。
 * <p>
 * 锁的检查、占用与释放必须和会话表在同一个监视器内完成：
 * 旧实现先移除会话再释放点位锁，中间窗口里同一玩家重新开箱时，
 * 旧会话收尾可能把新会话刚拿到的锁删掉。本类把锁表独立出来，
 * 但所有复合操作仍由 SearchManager 传入的同一把 monitor 保护。
 */
final class PointLockRegistry {

    private final Map<String, UUID> locks = new ConcurrentHashMap<String, UUID>();

    /**
     * 原子取锁。
     *
     * @param monitor  与会话表共享的监视器
     * @param sessions 用于拒绝同一玩家重复开箱
     * @return false 表示点位已被其他玩家占用或该玩家已有会话
     */
    boolean acquire(String pointKey, UUID playerId, Object monitor, SessionRegistry sessions) {
        if (pointKey == null || playerId == null) {
            return false;
        }
        synchronized (monitor) {
            if (sessions.contains(playerId)) {
                return false;
            }
            UUID owner = locks.putIfAbsent(pointKey, playerId);
            if (owner != null && !playerId.equals(owner)) {
                return false;
            }
            if (owner != null) {
                // 同 UUID 的旧锁但没有对应会话：上一次创建流程异常中断，清掉后重抢。
                locks.remove(pointKey, playerId);
                owner = locks.putIfAbsent(pointKey, playerId);
                if (owner != null && !playerId.equals(owner)) {
                    return false;
                }
            }
            return true;
        }
    }

    /** 释放点位锁；与 acquire/removeSession 共用同一把 monitor。 */
    void release(String pointKey, UUID playerId, Object monitor) {
        if (pointKey == null || playerId == null) {
            return;
        }
        synchronized (monitor) {
            locks.remove(pointKey, playerId);
        }
    }

    /** 释放但不额外加锁；调用方必须已经持有 monitor。 */
    void releaseLocked(String pointKey, UUID playerId) {
        if (pointKey != null && playerId != null) {
            locks.remove(pointKey, playerId);
        }
    }

    int size() {
        return locks.size();
    }

    void clear() {
        locks.clear();
    }
}
