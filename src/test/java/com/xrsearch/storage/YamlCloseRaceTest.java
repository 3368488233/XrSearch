package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** P0-04：关闭与在途异步 writer 竞态——最终快照必须先落盘，旧 writer 不得覆盖/清空。 */
class YamlCloseRaceTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void closeWaitsFinalSnapshotAndStaleQueuedWriterCannotClobber(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        YamlStorage storage = (YamlStorage) plugin.getStorage();
        UUID uuid = UUID.randomUUID();
        storage.setLastLootAsync(uuid, "world:1:64:1", 999L, null);
        FakeScheduler scheduler = FakeBukkit.scheduler();
        FakeScheduler.Task queued = scheduler.lastAsync();
        assertNotNull(queued);
        storage.close();
        storage.close(); // 幂等
        assertFalse(storage.saveNow(), "closed 状态必须拒绝异步/同步保存");
        assertTrue(Files.isRegularFile(dir.resolve("data.yml")), "最终快照必须先写盘");
        queued.run(); // 旧 writer 晚到：必须无副作用跳过
        storage.init();
        assertEquals(999L, storage.getLastLoot(uuid, "world:1:64:1"), "重新打开后最终快照仍完整");
        String text = new String(Files.readAllBytes(dir.resolve("data.yml")), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(text.contains("999"), "磁盘快照不得被旧 writer 覆盖为空: " + text);
        storage.close();
    }
}
