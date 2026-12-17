package com.xrsearch.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

/** P0-03：WAL 恢复顺序稳定、损坏行隔离、已提交不重放。 */
class RecoveryOrderTest {
    @Test
    void pendingClaimsPreserveInsertionOrderAndIgnoreMalformedLines(@TempDir Path dir) throws Exception {
        UUID owner = UUID.randomUUID();
        Path file = dir.resolve("claims.journal");
        ClaimJournal journal = new ClaimJournal(file.toFile(), null);
        String[] ops = {"op-1", "op-2", "op-3", "op-4"};
        for (int i = 0; i < ops.length; i++) {
            assertTrue(journal.begin(ops[i], owner, "world:" + i + ":64:1", 100 + i, 0.0D));
        }
        assertTrue(journal.mark(ops[1], ClaimJournal.State.PAID));
        assertTrue(journal.commit(ops[2], 300L));
        assertTrue(journal.rollback(ops[3]));
        String raw = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        Files.write(file, (raw + "broken-line\n\t\t\t\n").getBytes(StandardCharsets.UTF_8));
        ClaimJournal reopened = new ClaimJournal(file.toFile(), null);
        List<ClaimJournal.ClaimRecord> pending = reopened.pending();
        assertEquals(2, pending.size());
        assertEquals("op-1", pending.get(0).operationId);
        assertEquals(ClaimJournal.State.BEGIN, pending.get(0).state);
        assertEquals("op-2", pending.get(1).operationId);
        assertEquals(ClaimJournal.State.PAID, pending.get(1).state);
    }
}
