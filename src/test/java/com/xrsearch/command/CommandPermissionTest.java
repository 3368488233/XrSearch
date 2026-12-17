package com.xrsearch.command;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import com.xrsearch.web.WebEditorServer;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** P0-01：info/backup/edit/无权限四类主体越权测试。 */
class CommandPermissionTest {
    private XrSearchContext plugin;
    private XrCommand command;
    private WebEditorServer web;
    private static final String TOKEN = "permission-test-token-1234567890";

    @BeforeEach
    void setUp(@TempDir Path dir) {
        FakeBukkit.install();
        FakeBukkit.scheduler().clear();
        TestFixtures.writeLootTable(dir, "civilian", TestFixtures.simpleTable("civilian", org.bukkit.Material.DIRT, 100));
        SettingsSnapshot snapshot = TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override public void customize(Settings settings) {
                settings.webEditorEnabled = true;
                settings.webEditorBind = "127.0.0.1";
                settings.webEditorAllowRemote = false;
                settings.webEditorToken = TOKEN;
                settings.webEditorPort = 0;
                settings.webEditorPublicUrl = "";
            }
        });
        plugin = TestFixtures.createPlugin(dir, snapshot);
        plugin.getMessages().load();
        plugin.getLootManager().loadAll();
        web = new WebEditorServer(plugin);
        web.start();
        TestFixtures.attachWebEditor(plugin, web);
        command = new XrCommand(plugin);
    }

    @AfterEach
    void tearDown() {
        if (web != null) web.stop();
        if (plugin != null) plugin.getStorage().close();
        FakeBukkit.uninstall();
    }

    private static final class Sender {
        final Set<String> perms = new HashSet<String>();
        final List<String> messages = new ArrayList<String>();
        final CommandSender proxy;
        Sender(String... granted) {
            perms.addAll(Arrays.asList(granted));
            proxy = (CommandSender) Proxy.newProxyInstance(CommandPermissionTest.class.getClassLoader(),
                    new Class<?>[]{CommandSender.class}, new InvocationHandler() {
                        @Override public Object invoke(Object p, Method m, Object[] a) {
                            String n = m.getName();
                            if ("hasPermission".equals(n)) return Boolean.valueOf(perms.contains(String.valueOf(a[0])) || perms.contains("xrsearch.admin"));
                            if ("sendMessage".equals(n)) { messages.add(String.valueOf(a[0])); return null; }
                            if ("getName".equals(n)) return "Sender";
                            if ("isOp".equals(n)) return Boolean.FALSE;
                            if ("hashCode".equals(n)) return Integer.valueOf(System.identityHashCode(p));
                            if ("equals".equals(n)) return Boolean.valueOf(p == a[0]);
                            if ("toString".equals(n)) return "Sender";
                            return null;
                        }
                    });
        }
        String text() { return org.bukkit.ChatColor.stripColor(String.join("\n", messages)); }
    }

    @Test
    void infoOnlyCanReadStatusButTokenIsRedactedAndBackupIsDenied() {
        Sender info = new Sender("xrsearch.command.info");
        command.onCommand(info.proxy, null, "xrs", new String[]{"status"});
        assertFalse(info.text().contains(TOKEN), "status 不得泄露完整 token: " + info.text());
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(TOKEN.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder fp = new StringBuilder();
            for (int i = 0; i < 6; i++) fp.append(String.format("%02x", Integer.valueOf(digest[i] & 0xff)));
            assertTrue(info.text().contains(fp.toString()), "应只显示不可逆指纹");
        } catch (java.security.NoSuchAlgorithmException e) {
            fail(e);
        }
        Sender before = new Sender("xrsearch.command.info");
        command.onCommand(before.proxy, null, "xrs", new String[]{"compat", "backup-list"});
        assertTrue(before.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "仅 info 权限不得列出备份");
        Sender rollback = new Sender("xrsearch.command.info");
        command.onCommand(rollback.proxy, null, "xrs", new String[]{"compat", "rollback", "20260101-000000"});
        assertTrue(rollback.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "仅 info 权限不得恢复备份");
    }

    @Test
    void backupOnlyCanManageBackupsButCannotReadEditorUrl() {
        Sender backup = new Sender("xrsearch.command.backup");
        command.onCommand(backup.proxy, null, "xrs", new String[]{"backup", "list"});
        assertFalse(backup.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "有 backup 权限应允许列出备份");
        Sender editor = new Sender("xrsearch.command.backup");
        command.onCommand(editor.proxy, null, "xrs", new String[]{"editor"});
        assertTrue(editor.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "仅有 backup 权限不得读取完整编辑 URL");
    }

    @Test
    void editOnlyGetsAuthenticatedUrlButCannotRestoreOrListBackups() {
        Sender edit = new Sender("xrsearch.command.edit");
        command.onCommand(edit.proxy, null, "xrs", new String[]{"editor"});
        assertTrue(edit.text().contains(TOKEN) || edit.text().contains(web.authenticatedUrl()),
                "有 edit 权限应能通过私聊拿到完整编辑地址: " + edit.text());
        Sender backup = new Sender("xrsearch.command.edit");
        command.onCommand(backup.proxy, null, "xrs", new String[]{"compat", "backup-list"});
        assertTrue(backup.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "仅有 edit 权限不得读取备份列表");
    }

    @Test
    void noPermissionSubjectCannotUseAdminOrEditCommands() {
        Sender none = new Sender();
        for (String[] args : new String[][]{{"status"}, {"editor"}, {"compat", "backup-list"},
                {"backup"}, {"reload"}}) {
            Sender s = new Sender();
            command.onCommand(s.proxy, null, "xrs", args);
            assertTrue(s.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                    "无权限主体不得执行 " + Arrays.toString(args));
        }
        Sender admin = new Sender("xrsearch.admin");
        command.onCommand(admin.proxy, null, "xrs", new String[]{"compat", "backup-list"});
        assertFalse(admin.text().contains(org.bukkit.ChatColor.stripColor(plugin.getMessages().get("general.no-permission"))),
                "管理员总权限应允许备份管理");
    }
}
