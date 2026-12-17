package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** P1-02：突发 1000 次异步写入合并为一次落盘，且每个回调只能在真实写盘后收到结果。 */
class YamlIoBudgetTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void thousandAsyncMutationsWithinWindowMergeToOneWrite(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        YamlStorage storage = (YamlStorage) plugin.getStorage();
        UUID uuid = UUID.randomUUID();
        final AtomicInteger delivered = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        for (int i = 1; i <= 1000; i++) {
            storage.setLastLootAsync(uuid, "world:" + i + ":64:1", i, new java.util.function.Consumer<Boolean>() {
                @Override public void accept(Boolean ok) {
                    if (Boolean.TRUE.equals(ok)) delivered.incrementAndGet(); else failed.incrementAndGet();
                }
            });
        }
        FakeScheduler scheduler = FakeBukkit.scheduler();
        int asyncCount = 0;
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (task.async) asyncCount++;
        }
        assertEquals(1, asyncCount, "同一合并窗口 1000 次 mutation 只允许一个异步 writer");
        assertEquals(0, delivered.get(), "写盘前不得提前回调成功");
        scheduler.lastAsync().run();
        assertEquals(1000, delivered.get(), "全部等待回调必须在写盘后收到成功");
        assertEquals(0, failed.get());
        assertEquals(1000L, storage.getLastLoot(uuid, "world:1000:64:1"));
        assertTrue(java.nio.file.Files.size(dir.resolve("data.yml")) > 1000L);
        storage.close();
    }
}
