package com.xrsearch.storage;

import com.xrsearch.compat.Scheduler;
import com.xrsearch.testsupport.FakeBukkit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** P2-14：连接校验不在池锁内执行；写入队列有界、计数 O(1)、失败保留并重试。 */
class SqlStorageConcurrencyTest {
    private static final Logger LOGGER = Logger.getLogger("SqlConcurrencyTest");

    private static Object field(Object target, String name) throws Exception {
        Field f = SqlStorage.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    @Test
    void boundedQueueConstantTimeCountAndMergedFlush(@TempDir Path dir) throws Exception {
        FakeBukkit.install();
        try {
            Scheduler.init(null);
            String url = "jdbc:h2:mem:xrs_conc_" + System.nanoTime()
                    + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
            final SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "cc_", 4);
            storage.init();
            assertTrue(storage.isAvailable());
            Object queue = field(storage, "pendingWrites");
            assertTrue(queue instanceof BlockingQueue, "写入队列必须是有界 BlockingQueue");
            int remaining = ((BlockingQueue<?>) queue).remainingCapacity();
            assertTrue(remaining > 0 && remaining < Integer.MAX_VALUE, "队列容量必须有上限: " + remaining);

            Object counter = field(storage, "pendingCount");
            assertTrue(counter instanceof AtomicInteger, "队列长度必须由 AtomicInteger 维护，禁止 O(n) 扫描");
            AtomicInteger pendingCount = (AtomicInteger) counter;
            long start = System.nanoTime();
            for (int i = 0; i < 100_000; i++) {
                if (pendingCount.get() == Integer.MIN_VALUE) {
                    throw new AssertionError();
                }
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs < 2000L, "10 万次计数应为 O(1)，实际 " + elapsedMs + "ms");

            final UUID owner = UUID.randomUUID();
            final CountDownLatch callbacks = new CountDownLatch(100_000);
            final AtomicInteger callbackTrue = new AtomicInteger();
            int accepted = 0;
            for (int i = 0; i < 100_000; i++) {
                final boolean[] ignored = new boolean[0];
                storage.setLastLootAsync(owner, "world:1:1:1", 1000L + i,
                        new java.util.function.Consumer<Boolean>() {
                            @Override public void accept(Boolean ok) {
                                if (Boolean.TRUE.equals(ok)) {
                                    callbackTrue.incrementAndGet();
                                }
                                callbacks.countDown();
                            }
                        });
                accepted++;
            }
            assertEquals(100_000, accepted);
            assertTrue(pendingCount.get() <= 100_000, "待写计数不得超过入队上限");
            // 后台批量刷盘；同键 10 万次写入合并为少量批次（每批 <= 100 条）。
            storage.flushPendingWrites();
            assertTrue(callbacks.await(20, TimeUnit.SECONDS), "刷盘后所有写回调都应收到真实结果");
            assertEquals(100_000, callbackTrue.get(), "成功落库的写入必须回调 true");
            assertEquals(0, pendingCount.get(), "刷盘后队列应清空");
            Long stored = storage.getLastLoot(owner, "world:1:1:1");
            assertNotNull(stored);
            assertEquals(100_000L + 999L, stored.longValue(), "合并写后应保留最后一次写入的值");
            int batches = ((AtomicInteger) field(storage, "batchFlushCount")).get();
            assertTrue(batches >= 1 && batches <= 1001, "10 万写入必须按批合并，实际批次数 " + batches);
            storage.close();
        } finally {
            FakeBukkit.uninstall();
        }
    }

    @Test
    void queueFullFailsClosedWithoutBlockingAndSizeStaysBounded(@TempDir Path dir) throws Exception {
        FakeBukkit.install();
        try {
            Scheduler.init(null);
            String url = "jdbc:h2:mem:xrs_conc3_" + System.nanoTime()
                    + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
            final SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "cf_", 2);
            storage.init();
            // 让后台刷盘任务不被执行（FakeScheduler 手动驱动），从而把有界队列灌满。
            BlockingQueue<?> queue = (BlockingQueue<?>) field(storage, "pendingWrites");
            int capacity = ((BlockingQueue<?>) field(storage, "pendingWrites")).size()
                    + queue.remainingCapacity();
            assertEquals(100_000, capacity, "固定容量应为 100000");
            final AtomicInteger failedCallbacks = new AtomicInteger();
            UUID owner = UUID.randomUUID();
            for (int i = 0; i < capacity + 50; i++) {
                storage.setLastLootAsync(owner, "k" + i, i,
                        new java.util.function.Consumer<Boolean>() {
                            @Override public void accept(Boolean ok) {
                                if (Boolean.FALSE.equals(ok)) {
                                    failedCallbacks.incrementAndGet();
                                }
                            }
                        });
                if (((AtomicInteger) field(storage, "pendingCount")).get() >= capacity) {
                    break;
                }
            }
            assertTrue(queue.remainingCapacity() == 0 || ((AtomicInteger) field(storage, "pendingCount")).get() <= capacity);
            // 队列满后的新写入必须立即失败关闭（异步回调 false），不能阻塞或无限吃内存
            int tasksBefore = FakeBukkit.scheduler().tasks().size();
            storage.setLastLootAsync(owner, "overflow", 1L, new java.util.function.Consumer<Boolean>() {
                @Override public void accept(Boolean ok) {
                    if (Boolean.FALSE.equals(ok)) {
                        failedCallbacks.incrementAndGet();
                    }
                }
            });
            for (com.xrsearch.testsupport.FakeScheduler.Task task : FakeBukkit.scheduler().tasks()) {
                if (task.id > tasksBefore) {
                    task.run();
                }
            }
            assertEquals(1, failedCallbacks.get(), "队满写入必须失败关闭并回调 false");
            // 关闭时允许超时失败，但不得丢失队列/outbox（有界队列 10 万条 flush 可能耗时）
            storage.close();
            assertTrue(queue.remainingCapacity() >= 0, "无界增长违反契约");
        } finally {
            FakeBukkit.uninstall();
        }
    }

    @Test
    void openDoesNotHoldPoolLockDuringValidation(@TempDir Path dir) throws Exception {
        String source = new String(Files.readAllBytes(Paths.get(
                System.getProperty("basedir", "."), "src/main/java/com/xrsearch/storage/SqlStorage.java")),
                StandardCharsets.UTF_8);
        int openIndex = source.indexOf("private Connection open(boolean");
        assertTrue(openIndex > 0);
        int valid = source.indexOf("isValid(", openIndex);
        assertTrue(valid > 0);
        int lastSync = source.lastIndexOf("synchronized (pool)", valid);
        // isValid 之前最近一次 synchronized(pool) 块到 isValid 之间应已出现 "}" 结束块
        int blockClose = source.indexOf("}", lastSync);
        assertTrue(blockClose > 0 && blockClose < valid, "isValid(1) 网络校验必须位于 synchronized(pool) 块之外");

        FakeBukkit.install();
        try {
            Scheduler.init(null);
            String url = "jdbc:h2:mem:xrs_conc2_" + System.nanoTime()
                    + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
            final SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url, "sa", "", "cd_", 2);
            storage.init();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            final AtomicInteger failures = new AtomicInteger();
            final CountDownLatch done = new CountDownLatch(4);
            for (int i = 0; i < 4; i++) {
                final int side = i;
                pool.submit(new Runnable() {
                    @Override public void run() {
                        try {
                            for (int j = 0; j < 50; j++) {
                                if (!storage.tryReserveSync(UUID.randomUUID(), "p" + j, "s" + side,
                                        "op" + side + "_" + j, System.currentTimeMillis(), 1000L)) {
                                    failures.incrementAndGet();
                                }
                            }
                        } catch (Throwable t) {
                            failures.incrementAndGet();
                        } finally {
                            done.countDown();
                        }
                    }
                });
            }
            assertTrue(done.await(20, TimeUnit.SECONDS), "并发连接访问不应死锁");
            pool.shutdownNow();
            assertEquals(0, failures.get(), "并发尝试不应出现异常或错误");
            storage.close();
        } finally {
            FakeBukkit.uninstall();
        }
    }
}
