package com.xrsearch.web;

import com.xrsearch.config.Settings;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import static org.junit.jupiter.api.Assertions.*;

/** P0-06/P2-02：管理权限默认 false，Web 编辑器默认关闭。 */
class WebSecurityRegressionTest {
    @Test
    void sensitivePermissionsAndWebEditorDefaultToDisabled() throws Exception {
        YamlConfiguration plugin = new YamlConfiguration();
        InputStream yml = getClass().getClassLoader().getResourceAsStream("plugin.yml");
        assertNotNull(yml);
        try { plugin.load(new java.io.InputStreamReader(yml, "UTF-8")); } finally { yml.close(); }
        for (String perm : new String[]{"xrsearch.admin", "xrsearch.command.reload",
                "xrsearch.command.delete", "xrsearch.command.give", "xrsearch.command.migrate",
                "xrsearch.command.reset", "xrsearch.command.clean", "xrsearch.command.edit",
                "xrsearch.command.backup"}) {
            assertTrue(plugin.isSet("permissions." + perm), "权限必须显式声明: " + perm);
            assertFalse(plugin.getBoolean("permissions." + perm + ".default", false),
                    "管理/编辑权限默认必须为 false: " + perm);
        }
        Settings settings = new Settings(null);
        assertFalse(settings.webEditorEnabled, "Web 编辑器默认必须关闭");
    }
}
