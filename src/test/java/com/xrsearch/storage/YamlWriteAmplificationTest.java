package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** P1-02：1000 次领奖在合并窗口内写盘次数 <=20，重新打开包含全部 1000 条最新值且回调一致。 */
class YamlWriteAmplificationTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void thousandLootWritesWithinMergeWindowProduceAtMostTwentyDiskWritesAndSurviveReopen(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        YamlStorage storage = (YamlStorage) plugin.getStorage();
        UUID uuid = UUID.randomUUID();
        final AtomicInteger delivered = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();
        int beforeWrites = storage.writeCountForTests();
        for (int i = 1; i <= 1000; i++) {
            storage.setLastLootAsync(uuid, "world:" + i + ":64:1", i,
                    new java.util.function.Consumer<Boolean>() {
                        @Override public void accept(Boolean ok) {
                            if (Boolean.TRUE.equals(ok)) delivered.incrementAndGet(); else failed.incrementAndGet();
                        }
                    });
        }
        FakeScheduler scheduler = FakeBukkit.scheduler();
        int asyncTasks = 0;
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (task.async) asyncTasks++;
        }
        assertTrue(asyncTasks <= 20, "1000 次突发写入最多允许 20 个异步写任务，实测 " + asyncTasks);
        assertEquals(0, delivered.get(), "未落盘前不得回调成功");
        for (FakeScheduler.Task task : scheduler.tasks()) {
            if (task.async) task.run();
        }
        int diskWrites = storage.writeCountForTests() - beforeWrites;
        assertTrue(diskWrites <= 20, "合并窗口内实际写盘次数必须 <=20，实测 " + diskWrites);
        assertEquals(1000, delivered.get(), "全部 1000 个回调必须收到成功");
        assertEquals(0, failed.get(), "不得有失败回调");

        storage.close();
        // 模拟重启：新实例从同一 data.yml 读取，1000 条最新值必须一条不少。
        YamlStorage reopened = new YamlStorage(dir.toFile(), plugin.getLogger());
        reopened.init();
        for (int i = 1; i <= 1000; i++) {
            assertEquals(i, reopened.getLastLoot(uuid, "world:" + i + ":64:1"), "第 " + i + " 条最新值必须持久化");
        }
        reopened.close();
    }
}
