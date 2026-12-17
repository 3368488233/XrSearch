package com.xrsearch.storage;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.FakeScheduler;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** P0-03：WAL 崩溃语义——PAID 未发奖可回滚、AWARDED 未提交必须补写冷却、提交后不重复。 */
class CrashAtomicityTest {
    @BeforeEach void boot() { FakeBukkit.install(); FakeBukkit.scheduler().clear(); }
    @AfterEach void stop() { FakeBukkit.uninstall(); }

    @Test
    void walRecoveryCompletesAwardedAndRollsBackUnpaidWithoutDuplicates(@TempDir Path dir) {
        ClaimJournal journal = new ClaimJournal(dir.resolve("claims.journal").toFile(), null);
        UUID owner = UUID.randomUUID();
        String awardedOp = UUID.randomUUID().toString();
        String paidOp = UUID.randomUUID().toString();
        assertTrue(journal.begin(awardedOp, owner, "world:1:64:1", 1000L, 12.5D));
        assertTrue(journal.mark(awardedOp, ClaimJournal.State.PAID));
        assertTrue(journal.mark(awardedOp, ClaimJournal.State.AWARDED));
        assertTrue(journal.begin(paidOp, owner, "world:2:64:1", 2000L, 3.0D));
        assertTrue(journal.mark(paidOp, ClaimJournal.State.PAID));

        // 模拟进程被 kill -9：重新打开日志按最新状态恢复。
        ClaimJournal recovered = new ClaimJournal(dir.resolve("claims.journal").toFile(), null);
        List<ClaimJournal.ClaimRecord> pending = recovered.pending();
        assertEquals(2, pending.size());
        ClaimJournal.ClaimRecord awarded = recovered.find(awardedOp);
        assertEquals(ClaimJournal.State.AWARDED, awarded.state);
        assertEquals(12.5D, awarded.cost, 0.0001D);
        // 恢复：AWARDED 补写冷却后提交；PAID 未 AWARDED 退款并回滚。
        assertTrue(recovered.commit(awardedOp, 1234L));
        assertTrue(recovered.rollback(paidOp));
        assertTrue(recovered.pending().isEmpty(), "终态记录不得再次进入恢复队列");
        // 二次崩溃/重启不得重复发奖或扣费。
        ClaimJournal again = new ClaimJournal(dir.resolve("claims.journal").toFile(), null);
        assertTrue(again.pending().isEmpty());
        assertTrue(again.commit(awardedOp, 9999L), "已完成操作重复提交必须幂等且不改时间");
        assertEquals(1234L, again.find(awardedOp).lootTime, "已提交记录不能被二次恢复改写 ");
    }

    @Test
    void storageCommitLootAsyncUsesWalAndCooldownTogether(@TempDir Path dir) {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot());
        Storage storage = plugin.getStorage();
        UUID owner = UUID.randomUUID();
        String op = UUID.randomUUID().toString();
        final boolean[] begun = {false};
        storage.beginClaimAsync(op, owner, "world:3:64:1", 555L, 1.0D, new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean ok) { begun[0] = Boolean.TRUE.equals(ok); }
        });
        FakeScheduler.Task task = FakeBukkit.scheduler().lastAsync();
        assertNotNull(task);
        task.run();
        assertTrue(begun[0]);
        boolean[] committed = {false};
        storage.commitClaimAsync(op, 555L, new java.util.function.Consumer<Boolean>() {
            @Override public void accept(Boolean ok) { committed[0] = Boolean.TRUE.equals(ok); }
        });
        FakeBukkit.scheduler().lastAsync().run();
        assertTrue(committed[0]);
        assertTrue(storage.pendingClaims().isEmpty());
        storage.close();
    }
}
