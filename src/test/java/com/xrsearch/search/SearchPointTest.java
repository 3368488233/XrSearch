package com.xrsearch.search;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.*;

/** SearchPoint 构造安全与绑定语义回归。 */
class SearchPointTest {

    @Test
    void constructorInitializesBindingWithoutOverridableCall() throws Exception {
        SearchPoint point = new SearchPoint("world", 1, 2, 3, "civilian,mining");
        assertEquals("civilian,mining", point.getTable());
        assertEquals("civilian", point.getPrimaryTable());
        // setTable 保持可调用且声明 final，杜绝子类构造期被调用的 this-escape。
        assertTrue(Modifier.isFinal(SearchPoint.class.getMethod("setTable", String.class).getModifiers()));
        point.setTable("vip");
        assertEquals("vip", point.getTable());
        assertEquals("vip", point.getPrimaryTable());
    }

    @Test
    void nullAndOverlongTableSpecStayEmptyAndSafe() {
        SearchPoint point = new SearchPoint("world", 0, 0, 0, null);
        assertEquals("", point.getTable());
        assertTrue(point.getTableNames().isEmpty());
        assertTrue(point.getPrimaryTable().isEmpty());
        point.setTable(rep(SearchPoint.MAX_TABLE_SPEC_LENGTH + 1, "a"));
        assertEquals("", point.getTable());
    }

    private static String rep(int count, String unit) {
        StringBuilder builder = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(unit);
        }
        return builder.toString();
    }
}
