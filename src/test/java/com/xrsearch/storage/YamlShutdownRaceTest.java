package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.*;

/** P0-04：关闭与在途/排队异步 writer 竞态；10000 次双线程交错后 data.yml 非空且关闭后无写盘。 */
class YamlShutdownRaceTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void queuedWriterAfterCloseCannotRewriteFinalSnapshot(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        YamlStorage storage = (YamlStorage) plugin.getStorage();
        UUID uuid = UUID.randomUUID();
        storage.setLastLootAsync(uuid, "world:1:64:1", 123456L, null);
        FakeScheduler.Task queued = FakeBukkit.scheduler().lastAsync();
        assertNotNull(queued, "写入必须进入异步防抖队列");
        storage.close();
        assertTrue(Files.isRegularFile(dir.resolve("data.yml")));
        assertTrue(Files.size(dir.resolve("data.yml")) > 0L, "关闭必须写出非空 data.yml");
        queued.run();
        assertFalse(storage.saveNow(), "关闭后的 saveNow 必须被拒绝");
        long sizeAfterClose = Files.size(dir.resolve("data.yml"));
        String text = new String(Files.readAllBytes(dir.resolve("data.yml")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("123456"), "旧 writer 不得覆盖最终快照: " + text);
        storage.init();
        assertEquals(123456L, storage.getLastLoot(uuid, "world:1:64:1"), "重新打开必须读到写入值");
        assertEquals(sizeAfterClose, Files.size(dir.resolve("data.yml")), "关闭后无额外写盘");
        storage.close();
    }

    @Test
    void tenThousandConcurrentInterleavingsKeepNonEmptyAndRejectWritesAfterClose(@TempDir Path ignored) throws Exception {
        Path shm = java.nio.file.Paths.get("/dev/shm");
        Path dir = java.nio.file.Files.isDirectory(shm) && java.nio.file.Files.isWritable(shm)
                ? java.nio.file.Files.createTempDirectory(shm, "xrs-yaml-race-")
                : java.nio.file.Files.createTempDirectory(ignored, "xrs-yaml-race-");
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        final YamlStorage storage = (YamlStorage) plugin.getStorage();
        final UUID uuid = UUID.randomUUID();
        final String stableKey = "world:9:64:9";
        final int roundsPerLifecycle = 1000;
        final int lifecycles = 10; // 10 * 1000 = 10000 次双线程 CountDownLatch 交错
        final int[] totalInterleavings = {0};
        try {
            for (int lifecycle = 0; lifecycle < lifecycles; lifecycle++) {
                storage.init();
                FakeBukkit.scheduler().clear();
                final long expected = 900000L + lifecycle;
                assertTrue(storage.setLastLoot(uuid, stableKey, expected), "关闭前写入必须成功");
                final CountDownLatch[] go = new CountDownLatch[roundsPerLifecycle];
                final CountDownLatch[] done = new CountDownLatch[roundsPerLifecycle];
                for (int i = 0; i < roundsPerLifecycle; i++) {
                    go[i] = new CountDownLatch(1);
                    done[i] = new CountDownLatch(2);
                }
                final int closeRound = 300 + lifecycle * 17;
                final boolean[] writeResults = new boolean[roundsPerLifecycle];
                final int lc = lifecycle;
                Thread writer = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            for (int i = 0; i < roundsPerLifecycle; i++) {
                                go[i].await(3, TimeUnit.SECONDS);
                                try {
                                    writeResults[i] = storage.setLastLoot(uuid,
                                            "world:" + i + ":64:2", lc * 10000L + i);
                                } finally {
                                    done[i].countDown();
                                }
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }, "xrs-yaml-writer-" + lifecycle);
                Thread closer = new Thread(new Runnable() {
                    @Override public void run() {
                        try {
                            for (int i = 0; i < roundsPerLifecycle; i++) {
                                go[i].await(3, TimeUnit.SECONDS);
                                try {
                                    if (i == closeRound) {
                                        storage.close();
                                    }
                                } finally {
                                    done[i].countDown();
                                }
                            }
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    }
                }, "xrs-yaml-closer-" + lifecycle);
                writer.start();
                closer.start();
                for (int i = 0; i < roundsPerLifecycle; i++) {
                    go[i].countDown();
                    assertTrue(done[i].await(5, TimeUnit.SECONDS),
                            "生命周期 " + lifecycle + " 第 " + i + " 轮交错不得卡死");
                    totalInterleavings[0]++;
                }
                writer.join(5000L);
                closer.join(5000L);
                assertFalse(writer.isAlive() || closer.isAlive(), "交错线程必须正常退出");
                // 关闭前已确认的写入必须成功；close 轮之后的全部尝试必须被拒绝（一旦失败不得再成功）。
                assertTrue(writeResults[0], "关闭前写入必须成功");
                boolean sawRejected = false;
                for (int i = closeRound + 1; i < roundsPerLifecycle; i++) {
                    assertFalse(writeResults[i], "close 之后第 " + i + " 轮写入必须被拒绝");
                }
                for (int i = 0; i < roundsPerLifecycle; i++) {
                    if (!writeResults[i]) {
                        sawRejected = true;
                    } else {
                        assertFalse(sawRejected, "关闭后不得出现成功写入");
                    }
                }
                assertTrue(sawRejected, "必须实际观察到关闭后的拒绝写入");
                // 排队但尚未运行的 writer 在关闭后执行也必须无副作用。
                FakeScheduler scheduler = FakeBukkit.scheduler();
                for (FakeScheduler.Task task : scheduler.tasks()) {
                    if (task.async && !task.cancelled) {
                        task.run();
                    }
                }
                scheduler.clear();
                storage.close(); // 幂等
                assertFalse(storage.setLastLoot(uuid, stableKey, expected + 1L), "关闭后禁止新写入");
                Path data = dir.resolve("data.yml");
                assertTrue(Files.isRegularFile(data) && Files.size(data) > 0L,
                        "生命周期 " + lifecycle + " data.yml 必须非空");
                long sizeAfterClose = Files.size(data);
                // 重新打开验证关闭快照仍包含关闭前已确认的写入值。
                storage.init();
                assertEquals(expected, storage.getLastLoot(uuid, stableKey),
                        "生命周期 " + lifecycle + " 重新打开必须读到关闭前写入值");
                storage.close();
                assertTrue(Files.size(data) >= sizeAfterClose && Files.size(data) > 0L);
            }
        } finally {
            storage.close();
            try {
                java.nio.file.Files.deleteIfExists(dir.resolve("data.yml"));
                java.nio.file.Files.deleteIfExists(dir.resolve("claims.journal"));
                java.nio.file.Files.deleteIfExists(dir);
            } catch (Throwable cleanupFailure) { }
        }
        assertEquals(10000, totalInterleavings[0], "必须完成至少 10000 次双线程 CountDownLatch 交错");
    }
}
