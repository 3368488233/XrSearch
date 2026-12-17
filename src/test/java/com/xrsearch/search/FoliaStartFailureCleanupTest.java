package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** P0-05：Folia 调度失败/超时清理 starting 租约、点位锁与占位，迟到回调不能误清新生代。 */
class FoliaStartFailureCleanupTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void expiredStartingLeaseReleasesLockAndStaleGenerationCannotClearNewLease(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        SearchManager manager = plugin.getSearchManager();
        SessionRegistry registry = (SessionRegistry) TestFixtures.getField(SearchManager.class, manager, "sessions");
        UUID uuid = UUID.randomUUID();
        String key = "world:1:64:1";
        Method acquire = SearchManager.class.getDeclaredMethod("acquirePointLock", String.class, UUID.class);
        acquire.setAccessible(true);
        Method release = SearchManager.class.getDeclaredMethod("releasePointLock", String.class, UUID.class);
        release.setAccessible(true);
        assertTrue((Boolean) acquire.invoke(manager, key, uuid));
        SessionRegistry.StartingLease lease = registry.beginStarting(uuid);
        assertNotNull(lease);
        registry.bindStarting(uuid, lease.generation, key, "op-1", uuid);
        lease.deadline = 0L;
        manager.cleanupExpiredStarting();
        assertFalse(registry.isStarting(uuid), "超时租约必须清理");
        assertTrue((Boolean) acquire.invoke(manager, key, uuid), "超时清理后点位锁必须释放");
        release.invoke(manager, key, uuid);

        SessionRegistry.StartingLease oldLease = registry.beginStarting(uuid);
        assertNotNull(oldLease);
        assertTrue(registry.clearStarting(uuid, oldLease.generation));
        SessionRegistry.StartingLease newLease = registry.beginStarting(uuid);
        assertNotNull(newLease);
        assertFalse(registry.clearStarting(uuid, oldLease.generation), "迟到回调不得清理新租约");
        assertTrue(registry.isStartingGeneration(uuid, newLease.generation));
        assertNull(registry.beginStarting(uuid), "同一玩家并发入口只能有一个租约");
        registry.clearStarting(uuid, newLease.generation);
    }
}
