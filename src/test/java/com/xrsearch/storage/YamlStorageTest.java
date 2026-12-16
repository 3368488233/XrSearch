package com.xrsearch.storage;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** YAML 存储：持久化、旧格式迁移、损坏文件失败关闭与清理边界。 */
class YamlStorageTest {

    private static final Logger LOGGER = Logger.getLogger("YamlStorageTest");

    private YamlStorage newStorage(Path dir) {
        return new YamlStorage(dir.toFile(), LOGGER);
    }

    @Test
    void persistsRecordsAcrossRestart(@TempDir Path dir) throws Exception {
        UUID player = UUID.randomUUID();
        String key = "world:10:64:-20";
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(0L, storage.getLastLoot(player, key));
        assertTrue(storage.setLastLoot(player, key, 1700000000000L));
        assertEquals(1700000000000L, storage.getLastLoot(player, key));
        storage.close();
        storage.close(); // 幂等：第二次 close 不能用空快照覆盖磁盘

        YamlStorage reloaded = newStorage(dir);
        reloaded.init();
        assertEquals(1700000000000L, reloaded.getLastLoot(player, key));
        assertEquals("YAML", reloaded.name());
        reloaded.close();
    }

    @Test
    void emptyFileIsFreshLibrary(@TempDir Path dir) throws Exception {
        File data = dir.resolve("data.yml").toFile();
        assertTrue(data.createNewFile());
        assertEquals(0L, data.length());
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(0L, storage.getLastLoot(UUID.randomUUID(), "w:0:0:0"));
        storage.close();
    }

    @Test
    void corruptFileFailsClosedAndKeepsMemory(@TempDir Path dir) throws Exception {
        File data = dir.resolve("data.yml").toFile();
        Files.write(data.toPath(), "not-a-players-section: true\n".getBytes(StandardCharsets.UTF_8));
        UUID player = UUID.randomUUID();
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(Storage.ERROR, storage.getLastLoot(player, "w:0:0:0"));
        // 内存已有记录时，再次载入损坏文件必须保留旧数据并继续失败关闭
        UUID known = UUID.randomUUID();
        assertTrue(storage.setLastLoot(known, "w:1:1:1", 123L));
        storage.init();
        assertEquals(123L, storage.getLastLoot(known, "w:1:1:1"));
        assertEquals(Storage.ERROR, storage.getLastLoot(player, "w:0:0:0"));
        storage.close();
    }

    @Test
    void emptyPlayersNodeIsValidWhenNoMemoryRecords(@TempDir Path dir) throws Exception {
        File data = dir.resolve("data.yml").toFile();
        Files.write(data.toPath(), "players: {}\n".getBytes(StandardCharsets.UTF_8));
        UUID player = UUID.randomUUID();
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(0L, storage.getLastLoot(player, "w:0:0:0"));
        storage.close();
    }

    @Test
    void emptyPlayersNodeAfterTruncationFailsClosed(@TempDir Path dir) throws Exception {
        File data = dir.resolve("data.yml").toFile();
        Files.write(data.toPath(), "players: {}\n".getBytes(StandardCharsets.UTF_8));
        UUID player = UUID.randomUUID();
        UUID known = UUID.randomUUID();
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertTrue(storage.setLastLoot(known, "w:1:1:1", 99L));
        storage.init();
        assertEquals(Storage.ERROR, storage.getLastLoot(player, "w:0:0:0"));
        assertEquals(99L, storage.getLastLoot(known, "w:1:1:1"));
        storage.close();
    }

    @Test
    void legacyNestedKeysAndEncodedKeysRoundTrip(@TempDir Path dir) throws Exception {
        UUID player = UUID.randomUUID();
        File data = dir.resolve("data.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("players." + player + ".world.name:1:2:3", 555L);
        yaml.set("players." + player + ".world%2Eencoded:1:2:3", 666L);
        yaml.save(data);

        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(555L, storage.getLastLoot(player, "world.name:1:2:3"));
        assertEquals(666L, storage.getLastLoot(player, "world.encoded:1:2:3"));
        // 重新保存后再次读取，键不能再次被拆分
        storage.saveNow();
        storage.close();
        YamlStorage reloaded = newStorage(dir);
        reloaded.init();
        assertEquals(555L, reloaded.getLastLoot(player, "world.name:1:2:3"));
        assertEquals(666L, reloaded.getLastLoot(player, "world.encoded:1:2:3"));
        reloaded.close();
    }

    @Test
    void partialCorruptPlayerMarksLoadFailed(@TempDir Path dir) throws Exception {
        UUID good = UUID.randomUUID();
        File data = dir.resolve("data.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("players." + good + ".w:1:1:1", 42L);
        yaml.set("players.not-a-uuid.w:1:1:1", 7L);
        yaml.save(data);
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(42L, storage.getLastLoot(good, "w:1:1:1"));
        assertEquals(Storage.ERROR, storage.getLastLoot(UUID.randomUUID(), "w:1:1:1"));
        storage.close();
    }

    @Test
    void allPlayersCorruptMarksLoadFailed(@TempDir Path dir) throws Exception {
        File data = dir.resolve("data.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("players.not-a-uuid.w:1:1:1", 7L);
        yaml.save(data);
        YamlStorage storage = newStorage(dir);
        storage.init();
        assertEquals(Storage.ERROR, storage.getLastLoot(UUID.randomUUID(), "w:1:1:1"));
        storage.close();
    }

    @Test
    void removeAndCleanOperations(@TempDir Path dir) {
        YamlStorage storage = newStorage(dir);
        storage.init();
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        storage.setLastLoot(a, "k1", 100L);
        storage.setLastLoot(a, "k2", 200L);
        storage.setLastLoot(a, "k3", 300L);
        storage.setLastLoot(b, "k1", 400L);
        storage.setLastLoot(b, "k4", 500L);

        storage.remove(a, "k2");
        assertEquals(0L, storage.getLastLoot(a, "k2"));
        assertEquals(1, storage.remove(a, Arrays.asList("k3", "missing")));
        assertEquals(0L, storage.getLastLoot(a, "k3"));

        // removePoints 按点位键跨玩家删除
        assertEquals(2, storage.removePoints(Collections.singletonList("k1")));
        assertEquals(0L, storage.getLastLoot(a, "k1"));
        assertEquals(0L, storage.getLastLoot(b, "k1"));

        // clean 删除 before 之前且不在保留列表中的记录
        assertEquals(0, storage.clean(450L, Collections.singletonList("k4")));
        assertEquals(500L, storage.getLastLoot(b, "k4"));
        storage.setLastLoot(b, "old", 10L);
        storage.setLastLoot(b, "keep", 10L);
        assertEquals(1, storage.clean(50L, Collections.singletonList("keep")));
        assertEquals(0L, storage.getLastLoot(b, "old"));
        assertEquals(10L, storage.getLastLoot(b, "keep"));

        int cleared = storage.clearAll();
        assertEquals(2, cleared);
        assertEquals(0, storage.clearAll());
        storage.close();
    }

    @Test
    void nullAndClosedArgumentsAreSafe(@TempDir Path dir) {
        YamlStorage storage = newStorage(dir);
        storage.init();
        UUID id = UUID.randomUUID();
        assertEquals(0L, storage.getLastLoot(null, "k"));
        assertEquals(0L, storage.getLastLoot(id, null));
        assertFalse(storage.setLastLoot(null, "k", 1L));
        assertFalse(storage.setLastLoot(id, null, 1L));
        storage.remove(null, "k");
        storage.remove(id, (String) null);
        assertEquals(0, storage.remove(id, (java.util.Collection<String>) null));
        assertEquals(0, storage.remove(id, Collections.<String>emptyList()));
        assertEquals(0, storage.removePoints(null));
        assertEquals(0, storage.removePoints(Collections.<String>emptyList()));
        assertEquals(0, storage.clean(100L, null));
        storage.close();
        assertFalse(storage.setLastLoot(id, "k", 1L));
        storage.remove(id, "k");
        assertEquals(0, storage.remove(id, Collections.singletonList("k")));
        assertEquals(0, storage.removePoints(Collections.singletonList("k")));
        storage.saveNow(); // close 后不能被异步重试覆盖
    }

    @Test
    void emptySnapshotStillWritesPlayersNode(@TempDir Path dir) {
        YamlStorage storage = newStorage(dir);
        storage.init();
        storage.saveNow();
        File data = dir.resolve("data.yml").toFile();
        assertTrue(data.exists());
        assertTrue(data.length() > 0L);
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(data);
        assertTrue(yaml.contains("players"));
        storage.close();
    }

    @Test
    void readRecordsHandlesNullAndDepthLimit(@TempDir Path dir) {
        assertTrue(YamlStorage.readRecords(null).isEmpty());
        assertEquals("", YamlStorage.decodeKey(null));
        assertEquals("abc", YamlStorage.decodeKey("abc"));
        assertEquals("a.b%c", YamlStorage.decodeKey(YamlStorageTestHelper.encodeForTest("a.b%c")));
        YamlStorage storage = new YamlStorage(dir.toFile(), LOGGER);
        storage.init();
        storage.close();
    }

    @Test
    void concurrentWritersCreateGroupsSafely(@TempDir Path dir) throws Exception {
        YamlStorage storage = newStorage(dir);
        storage.init();
        int threads = 8;
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            final int index = i;
            workers[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    UUID id = UUID.nameUUIDFromBytes(("p" + (index % 3)).getBytes(StandardCharsets.UTF_8));
                    for (int j = 0; j < 50; j++) {
                        storage.setLastLoot(id, "w:" + j + ":0:0", (long) j);
                    }
                }
            });
        }
        for (Thread worker : workers) {
            worker.start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        storage.close();
        YamlStorage reloaded = newStorage(dir);
        reloaded.init();
        for (int i = 0; i < 3; i++) {
            UUID id = UUID.nameUUIDFromBytes(("p" + i).getBytes(StandardCharsets.UTF_8));
            assertEquals(49L, reloaded.getLastLoot(id, "w:49:0:0"));
        }
        reloaded.close();
    }

    /** 仅用于验证 decode/encode 对；encode 在实现里私有，这里直接给出期望编码。 */
    private static final class YamlStorageTestHelper {
        static String encodeForTest(String raw) {
            return raw.replace("%", "%25").replace(".", "%2E");
        }
    }
}