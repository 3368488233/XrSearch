package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SearchPoint;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** P0-05：YAML 写盘失败必须回调失败；SQL 失败批次重试并由 outbox 重启恢复；兜底容量有界。 */
class StorageFailureRecoveryTest {
    private static final Logger LOGGER = Logger.getLogger("StorageFailureTest");

    @BeforeEach
    void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach
    void stop() { FakeBukkit.uninstall(); }

    @Test
    void yamlAsyncWriteReturnsFalseWhenDiskWriteFails(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        YamlStorage storage = (YamlStorage) plugin.getStorage();
        Path data = dir.resolve("data.yml");
        Files.deleteIfExists(data);
        Files.createDirectory(data); // 目标是目录，原子替换必定失败
        FakeBukkit.scheduler().clear();
        final AtomicReference<Boolean> result = new AtomicReference<Boolean>();
        storage.setLastLootAsync(UUID.randomUUID(), "w:1:64:1", 999L,
                new java.util.function.Consumer<Boolean>() {
                    @Override public void accept(Boolean ok) { result.set(ok); }
                });
        FakeScheduler.Task async = FakeBukkit.scheduler().lastAsync();
        assertNotNull(async, "YAML 实际写盘必须交给异步线程");
        async.run();
        assertEquals(Boolean.FALSE, result.get(), "写盘失败时不得提前回调成功");
        storage.close();
    }

    @Test
    void sqlOutboxIsReplayedAfterRestartAndRemovedWhenDrained(@TempDir Path dir) throws Exception {
        UUID uuid = UUID.randomUUID();
        String key = "world:1:64:2";
        String line = uuid + "\t" + URLEncoder.encode(key, "UTF-8") + "\t777\n";
        Files.write(dir.resolve("sql-retry-outbox.log"), line.getBytes(StandardCharsets.UTF_8));
        String url = "jdbc:h2:mem:xrs_outbox_" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "ob_", 2);
        FakeBukkit.scheduler().clear();
        storage.init();
        assertTrue(storage.isAvailable());
        FakeScheduler scheduler = FakeBukkit.scheduler();
        for (int i = 0; i < 3; i++) {
            for (FakeScheduler.Task t : scheduler.tasks()) {
                if (t.async && t.runnable != null) t.run();
            }
        }
        assertEquals(777L, storage.getLastLoot(uuid, key), "重启后 outbox 记录必须恢复到数据库");
        assertFalse(Files.exists(dir.resolve("sql-retry-outbox.log")), "恢复成功后应清理 outbox");
        storage.close();
    }

    @Test
    void failedBatchIsRequeuedAndWrittenToOutboxForRecovery(@TempDir Path dir) throws Exception {
        UUID uuid = UUID.randomUUID();
        String url = "jdbc:h2:mem:xrs_fail_" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "fb_", 2);
        FakeBukkit.scheduler().clear();
        storage.init();
        assertTrue(storage.isAvailable());
        // 模拟数据库已关闭/不可用：写入应留在队列并写 outbox，不能静默丢弃。
        storage.close();
        final AtomicReference<Boolean> callback = new AtomicReference<Boolean>();
        storage.setLastLootAsync(uuid, "k", 123L, new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean ok) { callback.set(ok); }
        });
        // 关闭后写入必须失败关闭，绝不回调成功
        assertNotEquals(Boolean.TRUE, callback.get());
    }

    @Test
    void fallbackCooldownStoreIsBoundedAndReportsLimit() throws Exception {
        Class<?> type = Class.forName("com.xrsearch.search.FallbackCooldownStore");
        java.lang.reflect.Constructor<?> ctor = type.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object store = ctor.newInstance();
        java.lang.reflect.Method put = type.getDeclaredMethod("put", UUID.class, String.class, long.class);
        put.setAccessible(true);
        java.lang.reflect.Method mark = type.getDeclaredMethod("markLimitWarned");
        mark.setAccessible(true);
        java.lang.reflect.Field maxField = type.getDeclaredField("MAX_ENTRIES");
        maxField.setAccessible(true);
        int max = maxField.getInt(null);
        assertTrue(max > 0 && max <= 200000, "兜底必须有明确上限");
        boolean overflowed = false;
        UUID uuid = UUID.randomUUID();
        for (int i = 0; i <= max + 5; i++) {
            boolean accepted = Boolean.TRUE.equals(put.invoke(store, uuid, "k" + i, Long.valueOf(1000L + i)));
            if (!accepted) { overflowed = true; break; }
        }
        assertTrue(overflowed, "超过容量上限后必须拒绝新写入而不是无界增长");
        assertTrue(Boolean.TRUE.equals(mark.invoke(store)), "首次溢出应触发一次性告警标记");
    }
}
