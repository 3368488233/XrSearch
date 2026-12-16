package com.xrsearch.loot;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 条件判定的全部类型分支：世界、高度、时间、天气、模式、群系与失败关闭。 */
class ConditionCheckerLogicTest {

    static final class Fake {
        String worldName = "world";
        double y = 64.0D;
        long time = 1000L;
        boolean storm = false;
        boolean thunder = false;
        GameMode mode = GameMode.SURVIVAL;
        String biome = "PLAINS";
        boolean biomeThrows = false;
        final Map<String, Boolean> perms = new HashMap<String, Boolean>();

        Player player() {
            final World world = (World) Proxy.newProxyInstance(ConditionCheckerLogicTest.class.getClassLoader(),
                    new Class<?>[]{World.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if ("getName".equals(name)) return worldName;
                        if ("getTime".equals(name)) return time;
                        if ("hasStorm".equals(name)) return storm;
                        if ("isThundering".equals(name)) return thunder;
                        return null;
                    });
            final Block block = (Block) Proxy.newProxyInstance(ConditionCheckerLogicTest.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (proxy, method, args) -> {
                        if ("getBiome".equals(method.getName())) {
                            if (biomeThrows) throw new IllegalStateException("unsupported");
                            return org.bukkit.block.Biome.valueOf(biome);
                        }
                        return null;
                    });
            final Location location = new Location(world, 0.0D, y, 0.0D) {
                @Override
                public Block getBlock() {
                    return block;
                }
            };
            return (Player) Proxy.newProxyInstance(ConditionCheckerLogicTest.class.getClassLoader(),
                    new Class<?>[]{Player.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if ("getWorld".equals(name)) return world;
                        if ("getLocation".equals(name)) return location;
                        if ("getGameMode".equals(name)) return mode;
                        if ("hasPermission".equals(name)) {
                            Boolean value = perms.get(String.valueOf(args[0]));
                            return value == null ? Boolean.FALSE : value;
                        }
                        if ("getName".equals(name)) return "Steve";
                        if (method.getReturnType() == boolean.class) return Boolean.FALSE;
                        return null;
                    });
        }
    }

    @Test
    void evaluatesWorldHeightTimeWeatherGamemodeBiome() {
        Fake fake = new Fake();
        Player p = fake.player();
        assertTrue(ConditionChecker.check(Arrays.asList("world:world", "y:0-100", "y:>=64", "y:<65"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("world:nether"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("!world:nether"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("time:day"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("time:night"), p));
        fake.time = 15000L;
        assertTrue(ConditionChecker.check(Collections.singletonList("time:night"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("time:day"), p));

        assertTrue(ConditionChecker.check(Collections.singletonList("weather:clear"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("weather:sun"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("weather:rain"), p));
        fake.storm = true;
        assertFalse(ConditionChecker.check(Collections.singletonList("weather:clear"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("weather:rain"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("weather:storm"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("weather:thunder"), p));
        fake.thunder = true;
        assertTrue(ConditionChecker.check(Collections.singletonList("weather:thunder"), p));

        assertTrue(ConditionChecker.check(Collections.singletonList("gamemode:survival"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("gamemode:creative"), p));
        fake.mode = GameMode.CREATIVE;
        assertTrue(ConditionChecker.check(Collections.singletonList("gamemode:creative"), p));

        assertTrue(ConditionChecker.check(Collections.singletonList("biome:PLAINS,DESERT"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("biome:desert, plains"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("biome:DESERT"), p));
        fake.biomeThrows = true;
        assertFalse(ConditionChecker.check(Collections.singletonList("biome:PLAINS"), p));
        // 群系读取异常时按未知群系处理：正向条件不匹配，取反后为真
        assertTrue(ConditionChecker.check(Collections.singletonList("!biome:PLAINS"), p));
    }

    @Test
    void permissionsAndNegation() {
        Fake fake = new Fake();
        fake.perms.put("xrsearch.vip", Boolean.TRUE);
        Player p = fake.player();
        assertTrue(ConditionChecker.check(Collections.singletonList("permission:xrsearch.vip"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("permission:xrsearch.other"), p));
        assertTrue(ConditionChecker.check(Collections.singletonList("!permission:xrsearch.other"), p));
        assertEquals("permission:xrsearch.other",
                ConditionChecker.firstFailure(Arrays.asList("", "  ", "permission:xrsearch.vip",
                        "permission:xrsearch.other", "world:world"), p));
        assertNull(ConditionChecker.firstFailure(Arrays.asList("permission:xrsearch.vip"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("permission:"), p));
        assertFalse(ConditionChecker.check(Collections.singletonList("!permission:"), p));
    }

    @Test
    void malformedUnknownAndDisabledTypesFailClosed() {
        Player p = new Fake().player();
        for (String bad : Arrays.asList(
                "unknown:value", "nocolon", ":value", "world:", "y:", "y:abc",
                "time:noon", "weather:fog", "gamemode:notamode", "biome:",
                "money:>=0", "placeholder:%x%>=1", "!unknown:x", "!world:")) {
            assertFalse(ConditionChecker.check(Collections.singletonList(bad), p),
                    "非法/不可用条件应失败关闭: " + bad);
            assertEquals(bad, ConditionChecker.firstFailure(Collections.singletonList(bad), p));
        }
        // 空白项跳过，其余条件仍正常判定
        assertTrue(ConditionChecker.check(Arrays.asList(null, "", "  ", "world:world"), p));
        assertNull(ConditionChecker.firstFailure(Arrays.asList(null, "  "), p));
        // 数值边界额外覆盖
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(5D, "<=5"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(5.1D, ">5"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(5D, "5"));
        assertEquals(Boolean.FALSE, ConditionChecker.checkNumber(4D, "5"));
        assertEquals(null, ConditionChecker.checkNumber(5D, "1--"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(-3D, "-5--1"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(1e-3D, "1e-4-1e-2"));
        assertEquals(Boolean.TRUE, ConditionChecker.checkNumber(0D, "-1-1"));
    }

    @Test
    void describeTruncatesLongLists() {
        StringBuilder many = new StringBuilder();
        java.util.List<String> list = new java.util.ArrayList<String>();
        for (int i = 0; i < 20; i++) {
            list.add("permission:very.long.permission.node." + i);
            many.append("permission:very.long.permission.node.").append(i).append(", ");
        }
        String text = ConditionChecker.describe(list);
        assertTrue(text.length() <= 60);
        assertTrue(text.endsWith("..."));
        assertTrue(ConditionChecker.describe(Collections.singletonList("world:world")).contains("world:world"));
    }
}
