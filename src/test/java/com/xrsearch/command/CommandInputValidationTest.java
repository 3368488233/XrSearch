package com.xrsearch.command;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** P2-13：非法数值必须拒绝，不得回退为 0/64/1 等可执行值。 */
class CommandInputValidationTest {
    private XrSearchContext plugin;
    private XrCommand command;
    private Player player;
    private FakeBukkitState ignored;

    private static final class FakeBukkitState {}

    @BeforeEach
    void setUp(@TempDir Path dir) {
        FakeBukkit.install();
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", Material.DIRT, 100));
        SettingsSnapshot snapshot = TestFixtures.snapshot();
        plugin = TestFixtures.createPlugin(dir, snapshot);
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        command = new XrCommand(plugin);
        player = FakeBukkit.createPlayer("Admin", "world");
        FakeBukkit.state(player).grantedPermissions.add("xrsearch.admin");
        FakeBukkit.state(player).grantedPermissions.add("xrsearch.command.spill");
    }

    @AfterEach
    void tearDown() {
        if (plugin != null) plugin.getStorage().close();
        FakeBukkit.uninstall();
    }

    private void assertRejected(String... args) {
        FakeBukkit.state(player).messages.clear();
        command.onCommand(player, null, "xrs", args);
        String all = org.bukkit.ChatColor.stripColor(String.join("\n", FakeBukkit.state(player).messages));
        assertTrue(all.contains("数字格式错误"),
                "应提示非法数字: " + java.util.Arrays.toString(args) + " -> " + all);
        assertTrue(FakeBukkit.worlds().dropped("world").isEmpty(), "非法参数不得生成掉落物");
    }

    @Test
    void spillRejectsInvalidCoordinatesInsteadOfFallingBackToDefaults() {
        for (String bad : new String[]{"NaN", "Infinity", "-Infinity", "0x10", "30000001", "-30000001", "abc", "1.5"}) {
            assertRejected("spill", "civilian", bad, "64", "0");
        }
        for (String badY : new String[]{"-65", "321", "NaN", "abc"}) {
            assertRejected("spill", "civilian", "0", badY, "0");
        }
    }

    @Test
    void touchAutoAndGiveRejectNaNInfinityAndOutOfRange() {
        assertRejected("touch", "NaN");
        assertRejected("touch", "Infinity");
        assertRejected("touch", "0");
        assertRejected("touch", "257");
        assertRejected("auto", "civilian", "NaN");
        assertRejected("auto", "civilian", "0");
        assertRejected("auto", "civilian", "33");
        assertRejected("give", player.getName(), "civilian", "0");
        assertRejected("give", player.getName(), "civilian", "101");
        assertRejected("give", player.getName(), "civilian", "NaN");
    }

    @Test
    void validSpillStillWorksWithinBounds() {
        command.onCommand(player, null, "xrs", new String[]{"spill", "civilian", "1", "64", "2"});
        assertFalse(FakeBukkit.worlds().dropped("world").isEmpty(), "合法坐标应正常洒出战利品");
    }
}
