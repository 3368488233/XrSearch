package com.xrsearch.command;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 命令层最小回归：一级子命令补全不依赖插件实例，可在纯 JUnit 下验证。 */
class CommandTabTest {

    @Test
    void topLevelCompletionFiltersByPrefix() {
        XrCommand command = new XrCommand(null);
        List<String> result = command.onTabComplete(null, null, "xrs", new String[]{"re"});
        assertFalse(result.isEmpty());
        assertTrue(result.contains("reload"));
        assertTrue(result.contains("reset"));
        for (String value : result) {
            assertTrue(value.startsWith("re"), value);
        }
    }

    @Test
    void topLevelCompletionContainsCoreCommandsAndRejectsUnknown() {
        XrCommand command = new XrCommand(null);
        List<String> all = command.onTabComplete(null, null, "xrs", new String[]{""});
        assertTrue(all.contains("status"));
        assertTrue(all.contains("version"));
        assertTrue(all.contains("migrate"));
        assertTrue(command.onTabComplete(null, null, "xrs", new String[]{"zzz"}).isEmpty());
        assertTrue(command.onTabComplete(null, null, "xrs", new String[0]).isEmpty());
    }
}