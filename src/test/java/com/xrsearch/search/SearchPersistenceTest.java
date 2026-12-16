package com.xrsearch.search;

import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** points.yml 持久化层：加载校验、快照替换、异步写盘/版本丢弃、失败恢复与等待。 */
class SearchPersistenceTest {

    private static final Logger LOG = Logger.getLogger("SearchPersistenceTest");

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void reset() {
        FakeBukkit.scheduler().clear();
    }

    private static final class Fixture {
        final File file;
        final PointRepository points = new PointRepository();
        final FallbackCooldownStore fallback = new FallbackCooldownStore();
        final SearchPersistence persistence;

        Fixture(Path dir) {
            this(new File(dir.toFile(), "points.yml"));
        }

        Fixture(File file) {
            this.file = file;
            this.persistence = new SearchPersistence(LOG, file, points, fallback);
        }
    }

    @Test
    void loadMissingFileClearsEverything(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        f.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        f.points.virtualPut("ce:foo", "civilian");
        f.fallback.put(UUID.randomUUID(), "world:1:2:3", 123L);
        f.persistence.load();
        assertEquals(0, f.points.size());
        assertEquals(0, f.points.virtualSize());
        assertTrue(f.fallback.isEmpty());
    }

    @Test
    void loadValidFileParsesPointsVirtualAndFallbackRetention(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        String yaml = "points:\n"
                + "- world: world\n  x: 10\n  y: 64\n  z: -5\n  table: civilian,mining\n"
                + "  tier: gold\n  enabled: false\n  global-reset: 1700000000000\n"
                + "- world: ' world2 '\n  x: '20'\n  y: 70\n  z: 30\n  table: mining\n  enabled: true\n"
                + "- world: bad\n  x: 1\n  y: 2\n  z: 3\n  table: ','\n"
                + "- world: null\n  x: 1\n  y: 2\n  z: 3\n  table: civilian\n"
                + "- world: world\n  x: 1.5\n  y: 2\n  z: 3\n  table: civilian\n"
                + "- world: world\n  x: 99999999999\n  y: 2\n  z: 3\n  table: civilian\n"
                + "- world: world\n  x: 1\n  y: 2\n  z: 3\n  table: civilian\n  global-reset: NaN\n"
                + "- world: world\n  x: 5\n  y: 6\n  z: 7\n  table: civilian\n  global-reset: Infinity\n"
                + "- world: world\n  x: 8\n  y: 9\n  z: 10\n  table: civilian\n  tier: '  '\n"
                + "virtual-tables:\n"
                + "  'ce:chest': civilian\n"
                + "  'npc:one': civilian\n"
                + "  'vote:two': civilian\n"
                + "  'dispenser:x': civilian\n"
                + "  'bag:x': civilian\n"
                + "  'ia:block': ' mining , civilian , mining '\n"
                + "  'nested':\n"
                + "    'deep': civilian\n"
                + "  'empty': ''\n"
                + "  'bad': ','\n";
        Files.write(f.file.toPath(), yaml.getBytes(StandardCharsets.UTF_8));
        f.fallback.put(UUID.randomUUID(), "world:10:64:-5", 1L);
        f.fallback.put(UUID.randomUUID(), "ce:chest", 2L);
        f.fallback.put(UUID.randomUUID(), "world:999:0:0", 3L);
        f.persistence.load();

        assertEquals(5, f.points.size());
        SearchPoint main = f.points.get("world:10:64:-5");
        assertNotNull(main);
        assertEquals("civilian,mining", main.getTable());
        assertEquals("gold", main.getTier());
        assertFalse(main.isEnabled());
        assertEquals(1700000000000L, main.getGlobalResetAt());
        SearchPoint second = f.points.get("world2:20:70:30");
        assertNotNull(second, "世界名应 trim 且字符串坐标可解析");
        assertEquals("mining", second.getTable());
        assertTrue(second.isEnabled());
        SearchPoint nanReset = f.points.get("world:1:2:3");
        assertNotNull(nanReset);
        assertEquals(0L, nanReset.getGlobalResetAt());
        SearchPoint infReset = f.points.get("world:5:6:7");
        assertNotNull(infReset);
        assertEquals(Long.MAX_VALUE, infReset.getGlobalResetAt());
        assertEquals(0L, f.points.get("world:1:2:3").getGlobalResetAt());
        assertEquals("civilian", f.points.virtualGet("ce:chest"));
        assertEquals("mining,civilian", f.points.virtualGet("ia:block"));
        assertEquals("civilian", f.points.virtualGet("nested.deep"));
        assertNull(f.points.virtualGet("npc:one"));
        assertNull(f.points.virtualGet("vote:two"));
        assertNull(f.points.virtualGet("dispenser:x"));
        assertNull(f.points.virtualGet("bag:x"));
        assertNull(f.points.virtualGet("empty"));
        assertNull(f.points.virtualGet("bad"));
        // 只保留仍存在的点位/虚拟键：保留 2 条、清理 1 条
        assertEquals(2, f.fallback.size());
    }

    @Test
    void loadInvalidFilesKeepsMemoryAndRestoresDirty(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        SearchPoint existing = new SearchPoint("world", 1, 2, 3, "civilian");
        f.points.put(existing.key(), existing);

        // 空文件
        Files.write(f.file.toPath(), new byte[0]);
        f.persistence.load();
        assertEquals(1, f.points.size());

        // 损坏/空 YAML
        Files.write(f.file.toPath(), "::: not yaml :::".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size());

        // 缺少 points 节点
        Files.write(f.file.toPath(), "other: 1\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size());

        // points 不是列表
        Files.write(f.file.toPath(), "points:\n  a: 1\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size());

        // points 元素不是键值对
        Files.write(f.file.toPath(), "points:\n- abc\n- 123\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size());

        // 点位全部无法解析（有列表元素但有效 0 条）
        Files.write(f.file.toPath(), "points:\n- world: world\n  x: bad\n  y: 2\n  z: 3\n  table: civilian\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size());

        // 先标记脏数据，再损坏加载：应保留脏标记并触发一次重新保存调度
        YamlConfiguration good = new YamlConfiguration();
        good.set("points", new java.util.ArrayList<Object>());
        good.save(f.file);
        f.points.put(existing.key(), existing);
        f.persistence.save();
        FakeScheduler.Task pending = FakeBukkit.scheduler().lastSync();
        assertNotNull(pending);
        Files.write(f.file.toPath(), "points:\n- not a map\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(1, f.points.size(), "坏文件不能清空内存点位");
        assertTrue(pending.cancelled, "旧保存任务应被取消");
        // 脏状态恢复后重新调度保存任务
        assertNotNull(FakeBukkit.scheduler().lastSync());
    }

    @Test
    void loadVirtualTablesNotSectionKeepsOldVirtual(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        f.points.virtualPut("ce:old", "civilian");
        Files.write(f.file.toPath(), "points: []\nvirtual-tables: not-a-section\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals("civilian", f.points.virtualGet("ce:old"));
    }

    @Test
    void loadVirtualTablesMissingKeepsOldVirtual(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        f.points.virtualPut("ce:old", "civilian");
        Files.write(f.file.toPath(), "points: []\n".getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals("civilian", f.points.virtualGet("ce:old"));
    }

    @Test
    void loadTooDeepAndLongVirtualKeys(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        StringBuilder yaml = new StringBuilder("points: []\nvirtual-tables:\n");
        yaml.append("  '").append(rep(260, "k")).append("': civilian\n");
        // 18 层嵌套，超过 depth 16 的分支应被忽略
        for (int i = 0; i < 18; i++) {
            yaml.append(rep(i + 1, "  ")).append("n").append(i).append(":\n");
        }
        yaml.append(rep(19, "  ")).append("leaf: civilian\n");
        Files.write(f.file.toPath(), yaml.toString().getBytes(StandardCharsets.UTF_8));
        f.persistence.load();
        assertEquals(0, f.points.virtualSize());
    }

    @Test
    void saveNowWritesPointsAndVirtualTables(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        SearchPoint point = new SearchPoint("world", 1, 2, 3, "civilian,mining");
        point.setTier("gold");
        point.setEnabled(false);
        point.setGlobalResetAt(12345L);
        f.points.put(point.key(), point);
        f.points.virtualPut("ce:chest", "civilian");
        f.persistence.saveNow();
        assertTrue(f.file.isFile());
        YamlConfiguration loaded = YamlConfiguration.loadConfiguration(f.file);
        assertEquals(1, loaded.getList("points").size());
        Map<?, ?> map = (Map<?, ?>) loaded.getList("points").get(0);
        assertEquals("world", map.get("world"));
        assertEquals(1, map.get("x"));
        assertEquals(2, map.get("y"));
        assertEquals(3, map.get("z"));
        assertEquals("civilian,mining", map.get("table"));
        assertEquals("gold", map.get("tier"));
        assertEquals(Boolean.FALSE, map.get("enabled"));
        assertEquals(12345L, ((Number) map.get("global-reset")).longValue());
        assertEquals("civilian", loaded.getString("virtual-tables.ce:chest"));

        // 重载应完全还原
        Fixture reloaded = new Fixture(dir);
        reloaded.persistence.load();
        assertEquals(1, reloaded.points.size());
        SearchPoint back = reloaded.points.get("world:1:2:3");
        assertNotNull(back);
        assertEquals("gold", back.getTier());
        assertFalse(back.isEnabled());
        assertEquals(12345L, back.getGlobalResetAt());
        assertEquals("civilian", reloaded.points.virtualGet("ce:chest"));
    }

    @Test
    void saveCoalescesAndAsyncWriteAndAwaitPending(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        f.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        f.persistence.save();
        f.persistence.save(); // 已有任务时合并，不再新建
        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task delayed = scheduler.lastSync();
        assertNotNull(delayed);
        assertEquals(1, scheduler.tasks().size());
        delayed.run();
        FakeScheduler.Task writer = scheduler.lastAsync();
        assertNotNull(writer, "写盘应交给异步任务");
        // 未执行异步写前，awaitPending 会超时返回 false
        assertFalse(f.persistence.awaitPending(25L));
        writer.run();
        assertTrue(f.persistence.awaitPending(1000L));
        assertTrue(f.file.isFile());
        // 没有脏数据时 flushIfDirty 不重写
        long modified = f.file.lastModified();
        String before = new String(Files.readAllBytes(f.file.toPath()), StandardCharsets.UTF_8);
        Thread.sleep(10L);
        f.persistence.flushIfDirty();
        assertEquals(before, new String(Files.readAllBytes(f.file.toPath()), StandardCharsets.UTF_8));
        assertTrue(modified <= f.file.lastModified());
    }

    @Test
    void flushIfDirtyWhenDirtyWritesImmediately(@TempDir Path dir) {
        Fixture f = new Fixture(dir);
        f.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        f.persistence.save();
        f.persistence.flushIfDirty();
        assertTrue(f.file.isFile());
        assertTrue(FakeBukkit.scheduler().lastSync().cancelled);
    }

    @Test
    void pendingWriteFailureCanBeRetriedAndVersionDiscarded(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        f.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        f.persistence.save();
        FakeScheduler.Task delayed = FakeBukkit.scheduler().lastSync();
        delayed.run();
        FakeScheduler.Task writer = FakeBukkit.scheduler().lastAsync();
        // 让目标是一个目录，写入必然失败，触发重试调度
        File blocker = new File(dir.toFile(), "blocked.yml");
        assertTrue(blocker.mkdir());
        Fixture blocked = new Fixture(blocker);
        blocked.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        blocked.persistence.save();
        FakeScheduler.Task blockedTask = FakeBukkit.scheduler().lastSync();
        blockedTask.run();
        FakeScheduler.Task blockedWriter = FakeBukkit.scheduler().lastAsync();
        blockedWriter.run();
        assertNotNull(FakeBukkit.scheduler().lastSync(), "失败后应安排重试任务");
        // 原 writer 正常执行完成
        writer.run();
        assertTrue(f.persistence.awaitPending(500L));
    }

    @Test
    void loadCancelsPendingSaveTaskAndMarksWrittenVersion(@TempDir Path dir) throws Exception {
        Fixture f = new Fixture(dir);
        f.points.put("world:1:2:3", new SearchPoint("world", 1, 2, 3, "civilian"));
        f.persistence.save();
        FakeScheduler.Task pending = FakeBukkit.scheduler().lastSync();
        assertNotNull(pending);
        f.persistence.load(); // 文件不存在，清空
        assertTrue(pending.cancelled);
        assertEquals(0, f.points.size());
    }

    private static String rep(int count, String unit) {
        StringBuilder builder = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(unit);
        }
        return builder.toString();
    }
}
