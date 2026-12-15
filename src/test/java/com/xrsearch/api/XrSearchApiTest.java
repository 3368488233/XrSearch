package com.xrsearch.api;

import com.xrsearch.api.event.XrLootEvent;
import com.xrsearch.loot.RollResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 公开 API 的最小契约：版本常量、事件可取消、物品列表可变约定。 */
class XrSearchApiTest {

    @Test
    void apiVersionIsPresent() {
        assertNotNull(XrSearchAPI.API_VERSION);
        assertTrue(XrSearchAPI.API_VERSION.startsWith("1."));
    }

    @Test
    void lootEventRemainsCancellable() {
        RollResult result = new RollResult();
        XrLootEvent event = new XrLootEvent(null, null, result);
        assertFalse(event.isCancelled());
        event.setCancelled(true);
        assertTrue(event.isCancelled());
        assertNotNull(event.getItems());
        assertTrue(event.getItems().isEmpty());
    }
}