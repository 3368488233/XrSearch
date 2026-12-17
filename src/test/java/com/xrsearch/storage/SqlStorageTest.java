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
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SQL 存储：使用内存 H2 真库验证建表、合并迁移、读写删清与连接池边界。 */
class SqlStorageTest {

    private static final Logger LOGGER = Logger.getLogger("SqlStorageTest");

    private static String memoryUrl() {
        return "jdbc:h2:mem:xrs_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
    }

    private static SqlStorage open(Path dir, String url, String prefix, int poolSize) {
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", prefix, poolSize);
        storage.init();
        assertTrue(storage.isAvailable(), "H2 内存库初始化失败: " + storage.failureReason());
        return storage;
    }

    @Test
    void crudOperationsOnRealH2(@TempDir Path dir) {
        SqlStorage storage = open(dir, memoryUrl(), "test_", 4);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        assertEquals(0L, storage.getLastLoot(a, "w:1:1:1"));
        assertTrue(storage.setLastLoot(a, "w:1:1:1", 100L));
        assertTrue(storage.setLastLoot(a, "w:1:1:1", 200L));
        assertEquals(200L, storage.getLastLoot(a, "w:1:1:1"));
        assertTrue(storage.setLastLoot(a, "w:2:2:2", 300L));
        assertTrue(storage.setLastLoot(b, "w:1:1:1", 400L));
        assertTrue(storage.setLastLoot(b, "w:3:3:3", 500L));

        storage.remove(a, "w:1:1:1");
        assertEquals(0L, storage.getLastLoot(a, "w:1:1:1"));
        assertEquals(300L, storage.getLastLoot(a, "w:2:2:2"));

        // 重复键去重，计数准确；null 键跳过
        assertEquals(1, storage.remove(a, Arrays.asList("w:2:2:2", "w:2:2:2", "missing", null)));
        assertEquals(0L, storage.getLastLoot(a, "w:2:2:2"));

        assertEquals(1, storage.removePoints(Arrays.asList("w:1:1:1", "w:1:1:1")));
        assertEquals(0L, storage.getLastLoot(b, "w:1:1:1"));
        assertEquals(500L, storage.getLastLoot(b, "w:3:3:3"));

        // clean 保留指定键，且只清理早于 before 的记录
        assertTrue(storage.setLastLoot(a, "old", 10L));
        assertTrue(storage.setLastLoot(a, "keep", 10L));
        assertTrue(storage.setLastLoot(a, "fresh", 900L));
        assertEquals(1, storage.clean(50L, Collections.singletonList("keep")));
        assertEquals(0L, storage.getLastLoot(a, "old"));
        assertEquals(10L, storage.getLastLoot(a, "keep"));
        assertEquals(900L, storage.getLastLoot(a, "fresh"));
        assertEquals(0, storage.clean(1L, null));

        assertEquals(3, storage.clearAll());
        assertEquals(0L, storage.getLastLoot(a, "keep"));
        assertEquals(0, storage.clean(100L, Collections.<String>emptyList()));
        assertTrue(storage.name().startsWith("H2"));
        storage.close();
    }

    @Test
    void importFromYamlMergesAndHandlesConflicts(@TempDir Path dir) throws Exception {
        SqlStorage storage = open(dir, memoryUrl(), "test_", 4);
        UUID player = UUID.randomUUID();
        assertTrue(storage.setLastLoot(player, "w:1:1:1", 100L));
        assertTrue(storage.setLastLoot(player, "only-db", 150L));

        File legacy = dir.resolve("data.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("players." + player + ".w:1:1:1", 999L);
        yaml.set("players." + player + ".only-yaml", 888L);
        yaml.set("players.not-a-uuid.w:1:1:1", 1L);
        yaml.save(legacy);

        assertEquals(2, storage.importFromYaml(legacy));
        // 合并策略：同键以 YAML 值覆盖
        assertEquals(999L, storage.getLastLoot(player, "w:1:1:1"));
        assertEquals(888L, storage.getLastLoot(player, "only-yaml"));
        assertEquals(150L, storage.getLastLoot(player, "only-db"));

        // 文件不存在 / 未启用时返回 -1；没有 players 节点返回 0
        assertEquals(-1, storage.importFromYaml(dir.resolve("missing.yml").toFile()));
        assertEquals(-1, storage.importFromYaml(null));
        File noPlayers = dir.resolve("noplayers.yml").toFile();
        Files.write(noPlayers.toPath(), "foo: bar\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(0, storage.importFromYaml(noPlayers));

        // 旧版点号嵌套键同样被还原
        File nested = dir.resolve("nested.yml").toFile();
        YamlConfiguration nestedYaml = new YamlConfiguration();
        nestedYaml.set("players." + player + ".world.name:1:2:3", 777L);
        nestedYaml.save(nested);
        assertEquals(1, storage.importFromYaml(nested));
        assertEquals(777L, storage.getLastLoot(player, "world.name:1:2:3"));
        storage.close();
    }

    @Test
    void invalidPrefixFallsBackToDefault(@TempDir Path dir) {
        SqlStorage storage = open(dir, memoryUrl(), "bad-prefix;drop", 2);
        UUID id = UUID.randomUUID();
        assertTrue(storage.setLastLoot(id, "k", 1L));
        assertEquals(1L, storage.getLastLoot(id, "k"));
        storage.close();
    }

    @Test
    void nullArgumentsAndUnavailableStorage(@TempDir Path dir) {
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), memoryUrl(), "sa", "", "t_", 2);
        // init 之前不可用
        assertFalse(storage.isAvailable());
        assertEquals(Storage.ERROR, storage.getLastLoot(UUID.randomUUID(), "k"));
        assertFalse(storage.setLastLoot(UUID.randomUUID(), "k", 1L));
        assertEquals(0, storage.remove(UUID.randomUUID(), Collections.singletonList("k")));
        assertEquals(0, storage.removePoints(Collections.singletonList("k")));
        assertEquals(0, storage.clearAll());
        assertEquals(0, storage.clean(100L, null));
        assertTrue(storage.name().contains("不可用"));
        storage.save();
        storage.close();

        storage.init();
        assertTrue(storage.isAvailable());
        assertEquals(Storage.ERROR, storage.getLastLoot(null, "k"));
        assertEquals(Storage.ERROR, storage.getLastLoot(UUID.randomUUID(), null));
        assertFalse(storage.setLastLoot(null, "k", 1L));
        storage.remove(null, "k");
        storage.remove(UUID.randomUUID(), Collections.<String>emptyList());
        storage.remove(UUID.randomUUID(), (java.util.Collection<String>) null);
        assertEquals(0, storage.removePoints(Collections.singletonList(null)));
        assertEquals(0, storage.removePoints(null));
        storage.close();

        // close 之后不可用，且可重复 close
        assertFalse(storage.isAvailable());
        assertEquals(Storage.ERROR, storage.getLastLoot(UUID.randomUUID(), "k"));
        assertFalse(storage.setLastLoot(UUID.randomUUID(), "k", 1L));
        storage.close();
    }

    @Test
    void badJdbcUrlReportsFailureReason(@TempDir Path dir) {
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), "jdbc:no-such-driver://x",
                "u", "p", "t_", 2);
        storage.init();
        assertFalse(storage.isAvailable());
        assertNotNull(storage.failureReason());
        assertTrue(storage.failureReason().contains("测试 JDBC 驱动不可用"));
        storage.close();
    }

    @Test
    void poolExhaustionFailsClosed(@TempDir Path dir) throws Exception {
        final SqlStorage storage = open(dir, memoryUrl(), "t_", 1);
        final UUID id = UUID.randomUUID();
        assertTrue(storage.setLastLoot(id, "k", 1L));
        // 正常归还后连续查询不应耗尽连接池
        for (int i = 0; i < 50; i++) {
            assertEquals(1L, storage.getLastLoot(id, "k"));
        }
        storage.close();
    }

    @Test
    void serverThreadFastFailsWhenPoolBusy(@TempDir Path dir) throws Exception {
        final SqlStorage storage = open(dir, memoryUrl(), "t_", 1);
        final UUID id = UUID.randomUUID();
        assertTrue(storage.setLastLoot(id, "k", 1L));
        java.lang.reflect.Field permitsField = SqlStorage.class.getDeclaredField("permits");
        permitsField.setAccessible(true);
        final java.util.concurrent.Semaphore permits =
                (java.util.concurrent.Semaphore) permitsField.get(storage);
        assertTrue(permits.tryAcquire());
        final long[] elapsedNanos = new long[]{-1L};
        final long[] value = new long[]{0L};
        try {
            Thread serverThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    long begin = System.nanoTime();
                    value[0] = storage.getLastLoot(id, "k");
                    elapsedNanos[0] = System.nanoTime() - begin;
                }
            }, "Server thread");
            serverThread.start();
            serverThread.join(3000L);
            assertFalse(serverThread.isAlive(), "主线程路径不得等待连接池");
            assertEquals(Storage.ERROR, value[0], "拿不到连接应快速失败，由上层回退兜底");
            assertTrue(elapsedNanos[0] >= 0L && elapsedNanos[0] < 500_000_000L,
                    "主线程路径应使用 tryAcquire(0, SECONDS) 快速失败，实测 "
                            + (elapsedNanos[0] / 1_000_000L) + "ms");
        } finally {
            permits.release();
            storage.close();
        }
    }

    @Test
    void concurrentAccessThroughPool(@TempDir Path dir) throws Exception {
        final SqlStorage storage = open(dir, memoryUrl(), "t_", 2);
        final int threads = 6;
        final CountDownLatch start = new CountDownLatch(1);
        final AtomicInteger failures = new AtomicInteger();
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            final int index = i;
            workers[i] = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        start.await();
                        UUID id = UUID.nameUUIDFromBytes(("player-" + (index % 2)).getBytes(StandardCharsets.UTF_8));
                        for (int j = 0; j < 40; j++) {
                            String key = "w:" + j + ":0:0";
                            if (!storage.setLastLoot(id, key, j)) {
                                failures.incrementAndGet();
                            }
                            if (storage.getLastLoot(id, key) != j) {
                                failures.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        failures.incrementAndGet();
                    }
                }
            });
        }
        for (Thread worker : workers) {
            worker.start();
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }
        assertEquals(0, failures.get());
        storage.close();
    }

    @Test
    void h2FileDatabaseSurvivesReopen(@TempDir Path dir) {
        String file = dir.resolve("db/test").toAbsolutePath().toString().replace('\\', '/');
        String url = "jdbc:h2:file:" + file + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;"
                + "CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1;TRACE_LEVEL_FILE=0";
        SqlStorage first = open(dir, url, "t_", 2);
        UUID id = UUID.randomUUID();
        assertTrue(first.setLastLoot(id, "w:0:0:0", 12345L));
        first.close();

        SqlStorage second = open(dir, url, "t_", 2);
        assertEquals(12345L, second.getLastLoot(id, "w:0:0:0"));
        second.close();
    }

    @Test
    void mysqlUrlUsesConfiguredTimezoneAndNoAutoReconnect() {
        String url = SqlStorage.buildMysqlUrl("db.example", 3307, "mc", true, "Asia/Shanghai");
        assertTrue(url.startsWith("jdbc:mysql://db.example:3307/mc?"));
        assertTrue(url.contains("useSSL=true"));
        assertTrue(url.contains("serverTimezone=Asia/Shanghai"));
        assertFalse(url.contains("autoReconnect"), "autoReconnect 已移除，由取连接前校验与失效重连替代");
        String custom = SqlStorage.buildMysqlUrl("127.0.0.1", 3306, "game", false, "UTC");
        assertTrue(custom.contains("serverTimezone=UTC"));
        assertFalse(custom.contains("serverTimezone=Asia/Shanghai"));
        // 默认 config.yml 值保持 Asia/Shanghai 兼容存量用户
        try (java.io.InputStream in = SqlStorageTest.class.getResourceAsStream("/config.yml")) {
            assertNotNull(in);
            YamlConfiguration defaults = YamlConfiguration.loadConfiguration(
                    new java.io.InputStreamReader(in, StandardCharsets.UTF_8));
            assertEquals("Asia/Shanghai", defaults.getString("storage.mysql.server-timezone"));
        } catch (java.io.IOException failure) {
            throw new AssertionError(failure);
        }
    }
}
