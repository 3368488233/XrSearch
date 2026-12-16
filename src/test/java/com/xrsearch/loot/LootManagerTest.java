package com.xrsearch.loot;

import com.xrsearch.testsupport.FakeBukkit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 战利品表管理器：加载/回退保护、增删改复制重命名、原文保存与引用清理。 */
class LootManagerTest {

    private static final Logger LOGGER = Logger.getLogger("LootManagerTest");
    private static final String VALID = "display-name: '&e测试'\nenabled: true\nentries:\n- money: 5\n";

    @BeforeAll
    static void installBukkit() {
        FakeBukkit.install();
    }

    @AfterAll
    static void restoreBukkit() {
        FakeBukkit.uninstall();
    }

    private static File write(File folder, String name, String body) throws Exception {
        File file = new File(folder, name);
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            assertTrue(parent.mkdirs());
        }
        Files.write(file.toPath(), body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    @Test
    void loadAllScansFiltersAndSorts(@TempDir Path dir) throws Exception {
        File folder = dir.resolve("loot").toFile();
        write(folder, "beta.yml", VALID.replace("测试", "Beta"));
        write(folder, "Alpha.yml", VALID);
        write(folder, "bad name.yml", VALID);
        write(folder, "notes.txt", "ignored");
        write(folder, "zero.yml", "");
        File zeroWithTable = write(folder, "zero_with_old.yml", VALID);

        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        // Alpha.yml 文件名含大写字母不合规，会被跳过
        assertNull(manager.getTable("Alpha"));
        assertNotNull(manager.getTable("beta"));
        assertNotNull(manager.getTable("zero_with_old"));
        assertEquals("beta", manager.getTable("BETA").getName());
        assertEquals("beta", manager.getTable("Beta").getName());
        assertTrue(manager.exists("beta"));
        assertFalse(manager.exists("missing"));
        assertFalse(manager.exists(null));
        assertNull(manager.getTable(null));
        assertEquals(2, manager.getTables().size());
        assertEquals(2, manager.getNames().size());
        assertEquals("beta", manager.getNames().get(0));
        assertEquals("zero_with_old", manager.getNames().get(1));
        long revision = manager.getRevision();
        assertTrue(revision >= 1L);
        assertNotNull(manager.getRoller());
        assertNotNull(manager.fileOf("beta"));
        assertTrue(manager.fileOf("beta").getPath().endsWith("beta.yml"));

        // 再次 loadAll 同版本只刷新标记，成功加载后 revision 递增
        manager.loadAll();
        assertTrue(manager.getRevision() > revision);
    }

    @Test
    void loadAllKeepsOldTablesWhenFilesBreak(@TempDir Path dir) throws Exception {
        File folder = dir.resolve("loot").toFile();
        write(folder, "keep.yml", VALID);
        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        LootTable original = manager.getTable("keep");
        assertNotNull(original);

        // 0 字节：保留旧表
        write(folder, "keep.yml", "");
        manager.loadAll();
        assertSame(original, manager.getTable("keep"));

        // 损坏 YAML：保留旧表
        write(folder, "keep.yml", "entries: not-a-list\n");
        manager.loadAll();
        assertSame(original, manager.getTable("keep"));

        // 目录里还有 yml 但全部加载失败：保留旧表
        write(folder, "broken.yml", "entries:\n- id: x\n");
        write(folder, "other.yml", "entries: nope\n");
        write(folder, "keep.yml", "entries: nope\n");
        manager.loadAll();
        assertSame(original, manager.getTable("keep"));

        // 管理员删光 yml：接受空表
        for (File file : folder.listFiles()) {
            assertTrue(file.delete());
        }
        manager.loadAll();
        assertTrue(manager.getTables().isEmpty());
    }

    @Test
    void loadAllFailsGracefullyWithoutWritableFolder(@TempDir Path dir) throws Exception {
        File blocker = dir.resolve("data").toFile();
        Files.write(blocker.toPath(), "i am a file".getBytes(StandardCharsets.UTF_8));
        LootManager manager = new LootManager(blocker, LOGGER, "1.0");
        manager.loadAll();
        assertTrue(manager.getTables().isEmpty());
    }

    @Test
    void legacyDefaultCleanupKeepsCustomSameNameFile(@TempDir Path dir) throws Exception {
        File folder = dir.resolve("loot").toFile();
        File legacyName = write(folder, "npc_supply.yml", VALID);
        write(folder, "fishing_default.yml", "custom content");
        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        // 内容与旧默认指纹不符，必须保留自定义文件
        assertTrue(legacyName.exists());
        assertTrue(manager.fileOf("fishing_default").exists());

        // 版本标记损坏时按首次安装处理，不崩溃
        File marker = dir.resolve(".defaults-version").toFile();
        Files.write(marker.toPath(), new byte[]{0, 1, 2, 3});
        LootManager second = new LootManager(dir.toFile(), LOGGER, "2.0");
        second.loadAll();
        assertTrue(legacyName.exists());
    }

    @Test
    void createCopyRenameDeleteLifecycle(@TempDir Path dir) throws Exception {
        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        LootTable a = manager.create("Demo Table!");
        assertNotNull(a);
        assertEquals("demo_table", a.getName());
        assertEquals("&fDemo Table!", a.getDisplayName());
        assertTrue(manager.isCurrent(a));
        assertTrue(manager.fileOf("demo_table").isFile());
        // 同名/磁盘已存在时拒绝创建
        assertNull(manager.create("demo_table"));
        write(dir.resolve("loot").toFile(), "ghost.yml", "entries: not-a-list\n");
        assertNull(manager.create("ghost"));

        // copy：从磁盘读取副本，显示名追加副本
        assertTrue(manager.copy("demo_table", "copy"));
        LootTable copied = manager.getTable("copy");
        assertNotNull(copied);
        assertTrue(copied.getDisplayName().endsWith("副本"));
        assertFalse(manager.copy("demo_table", "copy"));
        assertFalse(manager.copy("demo_table", "demo_table"));
        assertFalse(manager.copy("missing", "x"));
        // 目标文件被占用时拒绝
        write(dir.resolve("loot").toFile(), "occupied.yml", "whatever");
        assertFalse(manager.copy("demo_table", "occupied"));
        // 源文件不存在时拒绝
        LootTable phantom = manager.create("phantom");
        assertNotNull(phantom);
        assertTrue(manager.fileOf("phantom").delete());
        assertFalse(manager.copy("phantom", "phantom_copy"));

        // rename：自定义显示名（创建时传入的大小写/符号）不会被覆盖
        assertTrue(manager.rename("demo_table", "renamed"));
        LootTable renamed = manager.getTable("renamed");
        assertNotNull(renamed);
        assertEquals("renamed", renamed.getName());
        assertEquals("&fDemo Table!", renamed.getDisplayName());
        // 默认显示名（&f+表名）随重命名一起更新
        LootTable plain = manager.create("plain");
        assertNotNull(plain);
        assertEquals("&fplain", plain.getDisplayName());
        assertTrue(manager.rename("plain", "plain2"));
        assertEquals("&fplain2", manager.getTable("plain2").getDisplayName());
        assertFalse(manager.fileOf("renamed").getName().startsWith("demo_table"));
        assertFalse(manager.rename("renamed", "renamed"));
        assertFalse(manager.rename("renamed", "copy"));
        assertFalse(manager.rename("missing", "new"));
        // 自定义显示名不随重命名覆盖
        assertTrue(manager.copy("renamed", "custom_display"));
        LootTable custom = manager.getTable("custom_display");
        custom.setDisplayName("&c自定义名称");
        assertTrue(manager.save(custom));
        assertTrue(manager.rename("custom_display", "custom_renamed"));
        assertEquals("&c自定义名称", manager.getTable("custom_renamed").getDisplayName());
        // 旧文件不存在时拒绝
        LootTable noFile = manager.create("nofile");
        assertNotNull(noFile);
        assertTrue(manager.fileOf("nofile").delete());
        assertFalse(manager.rename("nofile", "new_nofile"));
        // 目标文件已存在时拒绝
        write(dir.resolve("loot").toFile(), "taken.yml", "whatever");
        assertFalse(manager.rename("renamed", "taken"));

        // save 校验对象身份
        LootTable stale = new LootTable("renamed");
        assertFalse(manager.save(stale));
        assertFalse(manager.save(null));
        assertTrue(manager.save(manager.getTable("renamed")));
        assertFalse(manager.isCurrent(stale));
        assertFalse(manager.isCurrent(null));

        // delete：同时清理其它表对它的子奖池引用
        LootTable collector = manager.create("collector");
        assertNotNull(collector);
        assertTrue(collector.addCollection("copy"));
        assertTrue(manager.save(collector));
        assertTrue(manager.delete("copy"));
        assertNull(manager.getTable("copy"));
        assertFalse(manager.getTable("collector").getCollections().contains("copy"));
        assertFalse(manager.delete("copy"));
        assertFalse(manager.delete("missing"));
    }

    @Test
    void renameCollectionReferencesAcrossTables(@TempDir Path dir) throws Exception {
        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        LootTable a = manager.create("a");
        LootTable b = manager.create("b");
        LootTable c = manager.create("c");
        assertNotNull(a);
        assertNotNull(b);
        assertNotNull(c);
        assertTrue(b.addCollection("a"));
        assertTrue(c.addCollection("a"));
        assertTrue(manager.save(b));
        assertTrue(manager.save(c));
        assertEquals(2, manager.renameCollectionReferences("a", "a_new"));
        assertEquals(1, manager.getTable("b").getCollections().size());
        assertEquals("a_new", manager.getTable("b").getCollections().get(0));
        assertEquals(0, manager.renameCollectionReferences("a", "a_new"));
        assertEquals(0, manager.renameCollectionReferences(null, "x"));
    }

    @Test
    void saveRawValidatesIdentityNameAndBody(@TempDir Path dir) throws Exception {
        LootManager manager = new LootManager(dir.toFile(), LOGGER, "1.0");
        manager.loadAll();
        LootTable table = manager.create("raw");
        assertNotNull(table);
        assertTrue(manager.saveRaw("raw", VALID));
        assertTrue(manager.fileOf("raw").length() > 0);
        assertFalse(manager.saveRaw("missing", VALID));
        assertFalse(manager.saveRaw((String) null, VALID));
        assertFalse(manager.saveRaw("raw", null));
        assertFalse(manager.saveRaw((LootTable) null, VALID));
        assertFalse(manager.saveRaw(table, null));
        assertFalse(manager.saveRaw(table, "wrong_name", VALID));
        assertFalse(manager.saveRaw(table, null, VALID));
        assertTrue(manager.saveRaw(table, "raw", VALID));
        LootTable stale = new LootTable("raw");
        assertFalse(manager.saveRaw(stale, VALID));
        assertFalse(manager.saveRaw(stale, "raw", VALID));
        long revision = manager.getRevision();
        assertTrue(manager.saveRaw(table, VALID));
        assertEquals(revision + 1, manager.getRevision());
    }
}