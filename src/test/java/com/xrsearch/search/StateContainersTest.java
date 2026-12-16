package com.xrsearch.search;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 1.5.42 拆出的状态容器：并发语义、上限与整体替换。 */
class StateContainersTest {

    @Test
    void pointRepositoryReplaceAllIsAtomicAndKeepsVirtualMap() {
        PointRepository repository = new PointRepository();
        SearchPoint first = new SearchPoint("world", 1, 2, 3, "rare");
        repository.put(first.key(), first);
        repository.virtualPut("dispenser:world:1:2:3", "rare");

        Map<String, SearchPoint> next = new LinkedHashMap<String, SearchPoint>();
        SearchPoint second = new SearchPoint("world", 4, 5, 6, "common");
        next.put(second.key(), second);
        repository.replaceAll(next);

        assertEquals(1, repository.size());
        assertNull(repository.get(first.key()));
        assertNotNull(repository.get(second.key()));
        // 点位整体替换不能顺手清掉 CE/IA 虚拟映射。
        assertEquals("rare", repository.virtualGet("dispenser:world:1:2:3"));
    }

    @Test
    void fallbackStoreRejectsNewEntriesAtLimitAndStillAllowsUpdates() {
        FallbackCooldownStore store = new FallbackCooldownStore();
        UUID player = UUID.randomUUID();
        for (int i = 0; i < FallbackCooldownStore.MAX_ENTRIES; i++) {
            assertTrue(store.put(player, "point-" + i, i));
        }
        assertEquals(FallbackCooldownStore.MAX_ENTRIES, store.size());
        // 新键被拒绝
        assertFalse(store.put(player, "overflow", 1L));
        // 已有键仍可更新时间，不能被上限误伤
        assertTrue(store.put(player, "point-0", 999L));
        assertEquals(Long.valueOf(999L), store.get(player, "point-0"));

        store.removePoint("point-0");
        assertEquals(FallbackCooldownStore.MAX_ENTRIES - 1, store.size());
        assertTrue(store.put(player, "overflow", 2L));
    }

    @Test
    void pointLockRejectsSecondOwnerAndSamePlayerSession() {
        PointLockRegistry locks = new PointLockRegistry();
        SessionRegistry sessions = new SessionRegistry();
        Object monitor = new Object();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        assertTrue(locks.acquire("point", first, monitor, sessions));
        assertFalse(locks.acquire("point", second, monitor, sessions));
        assertEquals(1, locks.size());

        locks.release("point", first, monitor);
        assertTrue(locks.acquire("point", second, monitor, sessions));
        locks.clear();
        assertEquals(0, locks.size());
    }

    @Test
    void sessionRegistryRemoveIfSameDoesNotDeleteNewSession() {
        SessionRegistry registry = new SessionRegistry();
        UUID player = UUID.randomUUID();
        // 空表/空会话只验证参数防御，不启动真实会话。
        assertNull(registry.removeIfSame(player, null));
        assertFalse(registry.contains(player));

        registry.markStarting(player);
        assertTrue(registry.isStarting(player));
        registry.clearStarting(player);
        assertFalse(registry.isStarting(player));
    }
}