package com.xrsearch.search;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 玩家会话表。
 * <p>
 * 只负责并发容器与“正在创建”标记，不处理点位锁与业务结算；
 * 这样会话生命周期与点位锁可以分别审计，又不会把 SearchManager 变成
 * 一个同时管理所有状态的上帝类。
 */
final class SessionRegistry {

    private final ConcurrentHashMap<UUID, SearchSession> sessions =
            new ConcurrentHashMap<UUID, SearchSession>();
    /** 正在创建的会话租约：生成号、点位锁、跨服占位与超时时间（P0-05）。 */
    static final class StartingLease {
        final UUID playerId;
        final long generation;
        volatile String pointKey;
        volatile String reservationId;
        volatile UUID reservationOwner;
        final long createdAt;
        volatile long deadline;

        StartingLease(UUID playerId, long generation, long now) {
            this.playerId = playerId;
            this.generation = generation;
            this.createdAt = now;
            this.deadline = now + 10_000L;
        }
    }

    private final ConcurrentHashMap<UUID, StartingLease> startingPlayers =
            new ConcurrentHashMap<UUID, StartingLease>();
    private final java.util.concurrent.atomic.AtomicLong startingGeneration =
            new java.util.concurrent.atomic.AtomicLong();

    SearchSession get(UUID playerId) {
        return playerId == null ? null : sessions.get(playerId);
    }

    /**
     * 只在当前值等于 expected 时移除，避免旧会话把玩家新开的会话误删。
     *
     * @return 被移除的会话；不匹配时返回 null
     */
    SearchSession removeIfSame(UUID playerId, SearchSession expected) {
        if (playerId == null || expected == null) {
            return null;
        }
        return sessions.remove(playerId, expected) ? expected : null;
    }

    void remove(UUID playerId) {
        if (playerId != null) {
            sessions.remove(playerId);
        }
    }

    boolean contains(UUID playerId) {
        return playerId != null && sessions.containsKey(playerId);
    }

    boolean containsKey(UUID playerId) {
        return contains(playerId);
    }

    SearchSession putIfAbsent(UUID playerId, SearchSession session) {
        if (playerId == null || session == null) {
            return null;
        }
        return sessions.putIfAbsent(playerId, session);
    }

    boolean remove(UUID playerId, SearchSession expected) {
        return playerId != null && expected != null && sessions.remove(playerId, expected);
    }

    java.util.Collection<SearchSession> values() {
        return sessions.values();
    }

    boolean markStarting(UUID playerId) {
        return beginStarting(playerId) != null;
    }

    StartingLease beginStarting(UUID playerId) {
        if (playerId == null) {
            return null;
        }
        StartingLease lease = new StartingLease(playerId, startingGeneration.incrementAndGet(),
                System.currentTimeMillis());
        return startingPlayers.putIfAbsent(playerId, lease) == null ? lease : null;
    }

    StartingLease startingLease(UUID playerId) {
        return playerId == null ? null : startingPlayers.get(playerId);
    }

    void bindStarting(UUID playerId, long generation, String pointKey, String reservationId,
                      UUID reservationOwner) {
        StartingLease lease = startingLease(playerId);
        if (lease != null && lease.generation == generation) {
            lease.pointKey = pointKey;
            lease.reservationId = reservationId;
            lease.reservationOwner = reservationOwner;
        }
    }

    void clearStarting(UUID playerId) {
        if (playerId != null) {
            startingPlayers.remove(playerId);
        }
    }

    /** 仅当仍是同一世代租约时清理，迟到回调不能清掉玩家新开始的租约。 */
    boolean clearStarting(UUID playerId, long generation) {
        if (playerId == null) {
            return false;
        }
        StartingLease lease = startingPlayers.get(playerId);
        return lease != null && lease.generation == generation
                && startingPlayers.remove(playerId, lease);
    }

    boolean isStarting(UUID playerId) {
        return playerId != null && startingPlayers.containsKey(playerId);
    }

    boolean isStartingGeneration(UUID playerId, long generation) {
        StartingLease lease = startingLease(playerId);
        return lease != null && lease.generation == generation;
    }

    List<StartingLease> expireStarting(long now) {
        List<StartingLease> expired = new ArrayList<StartingLease>();
        for (StartingLease lease : startingPlayers.values()) {
            if (now >= lease.deadline && startingPlayers.remove(lease.playerId, lease)) {
                expired.add(lease);
            }
        }
        return expired;
    }

    List<StartingLease> snapshotStarting() {
        return new ArrayList<StartingLease>(startingPlayers.values());
    }

    int size() {
        return sessions.size();
    }

    boolean isEmpty() {
        return sessions.isEmpty();
    }

    List<SearchSession> snapshotList() {
        return new ArrayList<SearchSession>(sessions.values());
    }

    void clear() {
        sessions.clear();
        startingPlayers.clear();
    }

}
