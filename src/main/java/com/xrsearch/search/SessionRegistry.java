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
    private final Set<UUID> startingPlayers = ConcurrentHashMap.newKeySet();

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
        return playerId != null && startingPlayers.add(playerId);
    }

    void clearStarting(UUID playerId) {
        if (playerId != null) {
            startingPlayers.remove(playerId);
        }
    }

    boolean isStarting(UUID playerId) {
        return playerId != null && startingPlayers.contains(playerId);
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
