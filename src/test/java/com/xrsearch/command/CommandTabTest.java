package com.xrsearch.command;

import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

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
    void unprivilegedTabCompletionHidesAdminCommands() {
        XrCommand command = new XrCommand(null);
        final java.util.Set<String> granted = new java.util.HashSet<String>();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(CommandTabTest.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("hasPermission".equals(name)) {
                            return Boolean.valueOf(granted.contains(String.valueOf(args[0])));
                        }
                        if ("isPermissionSet".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("getName".equals(name)) {
                            return "Guest";
                        }
                        if ("isOp".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("hashCode".equals(name)) {
                            return Integer.valueOf(1);
                        }
                        if ("equals".equals(name)) {
                            return Boolean.valueOf(proxy == args[0]);
                        }
                        if ("toString".equals(name)) {
                            return "Guest";
                        }
                        return null;
                    }
                });
        List<String> filtered = command.onTabComplete(sender, null, "xrs", new String[]{""});
        assertTrue(filtered.contains("version"), "无权限要求的基础命令应保留");
        assertTrue(filtered.contains("help"));
        for (String adminOnly : new String[]{"reload", "delete", "give", "migrate"}) {
            assertFalse(filtered.contains(adminOnly), "无权限玩家 Tab 不应看到管理命令: " + adminOnly);
        }
        // 嵌套参数补全同样要先校验一级子命令权限，不能借补全探测管理命令参数。
        assertTrue(command.onTabComplete(sender, null, "xrs", new String[]{"reload", ""}).isEmpty());
        // 授予单个权限后只放行对应子命令。
        granted.add("xrsearch.command.reload");
        List<String> grantedList = command.onTabComplete(sender, null, "xrs", new String[]{""});
        assertTrue(grantedList.contains("reload"));
        assertFalse(grantedList.contains("delete"));
        // xrsearch.admin 通配可看到全部管理命令。
        granted.add("xrsearch.admin");
        List<String> adminList = command.onTabComplete(sender, null, "xrs", new String[]{""});
        assertTrue(adminList.contains("reload"));
        assertTrue(adminList.contains("delete"));
        assertTrue(adminList.contains("give"));
        assertTrue(adminList.contains("migrate"));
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