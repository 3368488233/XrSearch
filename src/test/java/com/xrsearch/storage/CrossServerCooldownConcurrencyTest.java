package com.xrsearch.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** P0-04：两个独立存储实例共享同一数据库，同点并发只有一方能取得原子占位。 */
class CrossServerCooldownConcurrencyTest {
    private static final Logger LOGGER = Logger.getLogger("CrossServerTest");

    @Test
    void twoInstancesConcurrentReserveSamePointOnlyOneWinsForHundredRounds(@TempDir Path dir) throws Exception {
        String url = "jdbc:h2:file:" + dir.resolve("shared").toAbsolutePath()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        final SqlStorage first = SqlStorage.forTesting(LOGGER, dir.resolve("a").toFile(), url, "sa", "", "cs_", 2);
        final SqlStorage second = SqlStorage.forTesting(LOGGER, dir.resolve("b").toFile(), url, "sa", "", "cs_", 2);
        first.init();
        assertTrue(first.isAvailable());
        second.init();
        assertTrue(second.isAvailable(), "第二个实例应能连接同一数据库");
        final UUID owner = UUID.fromString("00000000-0000-0000-0000-000000000001");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 100; round++) {
                final String key = "world:" + round + ":64:0";
                final long now = System.currentTimeMillis();
                final CountDownLatch go = new CountDownLatch(1);
                final AtomicInteger winners = new AtomicInteger();
                final AtomicInteger errors = new AtomicInteger();
                final AtomicInteger finished = new AtomicInteger();
                final java.util.concurrent.atomic.AtomicReference<String> winOp =
                        new java.util.concurrent.atomic.AtomicReference<String>();
                final java.util.concurrent.atomic.AtomicReference<SqlStorage> winStorage =
                        new java.util.concurrent.atomic.AtomicReference<SqlStorage>();
                for (int side = 0; side < 2; side++) {
                    final int s = side;
                    pool.submit(new Runnable() {
                        @Override public void run() {
                            try {
                                go.await(5, TimeUnit.SECONDS);
                                SqlStorage storage = s == 0 ? first : second;
                                String op = "op-" + UUID.randomUUID();
                                if (storage.tryReserveSync(owner, key, "server-" + s, op, now, 60000L)) {
                                    winners.incrementAndGet();
                                    winOp.set(op);
                                    winStorage.set(storage);
                                }
                            } catch (Throwable failure) {
                                errors.incrementAndGet();
                            } finally {
                                finished.incrementAndGet();
                            }
                        }
                    });
                }
                go.countDown();
                // 等待两个任务完成本轮
                long deadline = System.currentTimeMillis() + 5000L;
                while (finished.get() < 2 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(1L);
                }
                if (winStorage.get() != null) {
                    winStorage.get().releaseReservationSync(owner, key, winOp.get());
                }
                assertEquals(0, errors.get(), "并发占位不应抛出未处理异常");
                assertEquals(1, winners.get(), "第 " + round + " 轮只能有一个实例占位成功");
            }
        } finally {
            pool.shutdownNow();
            first.close();
            second.close();
        }
    }

    @Test
    void expiredReservationCanBeTakenOverAtomicallyButLiveOneCannot(@TempDir Path dir) {
        String url = "jdbc:h2:mem:xrs_cs_" + System.nanoTime()
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "cx_", 2);
        storage.init();
        assertTrue(storage.isAvailable());
        UUID owner = UUID.randomUUID();
        long now = 1_000_000L;
        assertTrue(storage.tryReserveSync(owner, "p", "s1", "op1", now, 5000L));
        assertFalse(storage.tryReserveSync(owner, "p", "s2", "op2", now + 100L, 5000L),
                "未过期占位必须拒绝第二个操作");
        assertEquals(1, storage.cleanupExpiredReservationsSync(now + 6000L, 0L));
        assertTrue(storage.tryReserveSync(owner, "p", "s2", "op3", now + 6001L, 5000L),
                "过期占位必须可被新操作接管（崩溃恢复）");
        assertTrue(storage.releaseReservationSync(owner, "p", "op3"));
        storage.close();
    }
}
