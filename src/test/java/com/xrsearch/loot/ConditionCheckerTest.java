package com.xrsearch.loot;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 条件数值解析与失败关闭规则；不依赖运行中的 Bukkit 服务端。 */
class ConditionCheckerTest {

    @Test
    void numericComparisons() {
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(10.0D, ">=10"));
        assertEquals(Boolean.FALSE, ConditionChecker.checkNumber(9.99D, ">=10"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(9.99D, "<10"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(-5.0D, "-5"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(-2.0D, "-5--1"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(15.0D, "10-20"));
        assertEquals(Boolean.FALSE, ConditionChecker.checkNumber(21.0D, "10-20"));
    }

    @Test
    void malformedExpressionsFailClosed() {
        assertNull(ConditionChecker.checkNumber(1.0D, ""));
        assertNull(ConditionChecker.checkNumber(1.0D, "abc"));
        assertNull(ConditionChecker.checkNumber(1.0D, "10-"));
        assertNull(ConditionChecker.checkNumber(1.0D, ">=x"));
    }

    @Test
    void emptyAndNullConditionsPass() {
        assertTrue(ConditionChecker.check(null, null));
        assertTrue(ConditionChecker.check(Collections.<String>emptyList(), null));
        assertNull(ConditionChecker.firstFailure(null, null));
    }

    @Test
    void nullPlayerWithConditionsFailsClosed() {
        assertFalse(ConditionChecker.check(Arrays.asList("permission:xrsearch.use"), null));
        assertEquals("permission:xrsearch.use",
                ConditionChecker.firstFailure(Arrays.asList("permission:xrsearch.use"), null));
    }

    @Test
    void describeHandlesEmptyAndLongLists() {
        assertEquals("无", ConditionChecker.describe(null));
        String text = ConditionChecker.describe(Arrays.asList(
                "world:world", "y:>=60", "permission:xrsearch.use"));
        assertTrue(text.contains("world:world"));
        assertFalse(text.length() > 60);
    }
}