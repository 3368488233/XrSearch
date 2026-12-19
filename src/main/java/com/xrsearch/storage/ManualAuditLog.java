package com.xrsearch.storage;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Logger;

/**
 * P3-01（r10）：人工核对审计日志。提供循环完整写入、失败截断回滚、固定审计 ID/幂等追加键、
 * 以及“先在 pending sidecar 落盘 outcome，再幂等追加主审计；重启 recover 时 flushPending 补写”的可重试流程。
 */
public final class ManualAuditLog {

    public static final String FILE_NAME = "claims.journal.manual-audit.log";
    private static final Object FILE_LOCK = new Object();

    /** 测试注入：允许模拟 FileChannel 短写/写入部分字节后抛异常；生产环境为 null 走真实 channel.write。 */
    interface WriteInterceptor {
        int write(Path path, FileChannel channel, ByteBuffer buffer) throws IOException;
    }

    private static volatile WriteInterceptor testInterceptor;

    static void setTestWriteInterceptor(WriteInterceptor interceptor) {
        testInterceptor = interceptor;
    }

    static void clearTestWriteInterceptor() {
        testInterceptor = null;
    }

    private final File auditFile;
    private final File pendingFile;
    private final Logger logger;

    public ManualAuditLog(File auditFile, Logger logger) {
        this.auditFile = auditFile;
        this.pendingFile = new File(auditFile.getAbsoluteFile().getParentFile(),
                auditFile.getName() + ".pending");
        this.logger = logger;
    }

    public static ManualAuditLog inDataFolder(File dataFolder, Logger logger) {
        return new ManualAuditLog(new File(dataFolder, FILE_NAME), logger);
    }

    /** 人工决定开始审计：主日志同步落盘，失败则调用方必须拒绝后续经济动作。 */
    public boolean appendStart(String auditId, String operationId, String actor,
                               String decision, int attempt, String detail) {
        String line = formatLine(auditId, operationId, actor, decision, attempt,
                "start", "started", detail);
        String key = idempotencyKey(auditId, "start");
        return appendMainIdempotent(line, key, operationId);
    }

    /**
     * 人工决定结果审计：先把 outcome 幂等落盘到 pending sidecar，再幂等追加主日志；
     * 主日志写失败时明确返回 false 并保留 pending，重启 flushPending 可补写；不会产生半行/截断字段。
     */
    public boolean appendOutcome(String auditId, String operationId, String actor,
                                 String decision, int attempt, String outcome, String detail) {
        String line = formatLine(auditId, operationId, actor, decision, attempt,
                "outcome", outcome, detail);
        String key = idempotencyKey(auditId, "outcome");
        synchronized (FILE_LOCK) {
            if (readKeys(auditPath()).contains(key)) {
                removePendingLocked(key);
                return true;
            }
            boolean pendingSaved = appendPendingLocked(line, key, operationId);
            boolean mainSaved = appendMainIdempotentLocked(line, key, operationId);
            if (mainSaved) {
                removePendingLocked(key);
                return true;
            }
            if (!pendingSaved) {
                warn("人工审计 outcome 与 pending 均写入失败，无法重启补写: op=" + operationId
                        + " key=" + key);
            }
            return false;
        }
    }

    /**
     * 重启/恢复时幂等补写遗留 pending outcome：只追加主日志中不存在的 key，成功后移除对应 pending 项。
     * 返回本次实际补写行数；重复调用不会产生重复行。
     */
    public int flushPending() {
        synchronized (FILE_LOCK) {
            Path pending = pendingPath();
            try {
                repairTail(pending);
                if (!Files.exists(pending)) {
                    return 0;
                }
                List<String> lines = Files.readAllLines(pending, StandardCharsets.UTF_8);
                if (lines.isEmpty()) {
                    Files.deleteIfExists(pending);
                    return 0;
                }
                Set<String> mainKeys = readKeys(auditPath());
                List<String> remaining = new ArrayList<String>();
                int appended = 0;
                for (String line : lines) {
                    if (line == null || line.trim().isEmpty()) {
                        continue;
                    }
                    String key = extractKey(line);
                    if (key == null) {
                        remaining.add(line);
                        continue;
                    }
                    if (mainKeys.contains(key)) {
                        continue;
                    }
                    if (appendRawLineLocked(auditPath(), line)) {
                        mainKeys.add(key);
                        appended++;
                    } else {
                        remaining.add(line);
                    }
                }
                writePendingRemainingLocked(remaining);
                if (appended > 0 && logger != null) {
                    logger.info("人工审计 pending 补写完成: appended=" + appended
                            + " remaining=" + remaining.size());
                }
                return appended;
            } catch (Throwable failure) {
                warn("人工审计 pending 补写失败: " + failure.getMessage());
                return 0;
            }
        }
    }

    private Path auditPath() {
        return auditFile.toPath();
    }

    private Path pendingPath() {
        return pendingFile.toPath();
    }

    private static String idempotencyKey(String auditId, String phase) {
        return auditId + "#" + phase;
    }

    private String formatLine(String auditId, String operationId, String actor,
                              String decision, int attempt, String phase, String outcome, String detail) {
        String id = sanitize(auditId);
        String phaseValue = sanitize(phase);
        String key = id + "#" + phaseValue;
        return System.currentTimeMillis()
                + "\tid=" + id
                + "\tkey=" + sanitize(key)
                + "\top=" + sanitize(operationId)
                + "\tactor=" + sanitize(actor == null ? "unknown" : actor)
                + "\tdecision=" + sanitize(decision)
                + "\tattempt=" + attempt
                + "\tphase=" + phaseValue
                + "\toutcome=" + sanitize(outcome)
                + "\tdetail=" + sanitize(detail == null ? "-" : detail)
                + "\n";
    }

    private boolean appendMainIdempotent(String line, String key, String operationId) {
        synchronized (FILE_LOCK) {
            return appendMainIdempotentLocked(line, key, operationId);
        }
    }

    private boolean appendMainIdempotentLocked(String line, String key, String operationId) {
        try {
            if (readKeys(auditPath()).contains(key)) {
                return true;
            }
            return appendRawLineLocked(auditPath(), line);
        } catch (Throwable failure) {
            warn("写入人工核对审计失败: op=" + operationId + " key=" + key
                    + " 原因=" + failure.getMessage());
            return false;
        }
    }

    private boolean appendPendingLocked(String line, String key, String operationId) {
        try {
            Path pending = pendingPath();
            repairTail(pending);
            if (readKeys(pending).contains(key)) {
                return true;
            }
            return appendRawLineLocked(pending, line);
        } catch (Throwable failure) {
            warn("写入人工审计 pending 失败: op=" + operationId + " key=" + key
                    + " 原因=" + failure.getMessage());
            return false;
        }
    }

    private boolean appendRawLineLocked(Path target, String line) {
        try {
            ensureParent(target);
            repairTail(target);
            byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
            FileChannel channel = FileChannel.open(target, StandardOpenOption.CREATE,
                    StandardOpenOption.READ, StandardOpenOption.WRITE);
            long originalSize = channel.size();
            try {
                channel.position(originalSize);
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                int zeroProgress = 0;
                while (buffer.hasRemaining()) {
                    int written = writeStep(target, channel, buffer);
                    if (written < 0) {
                        throw new IOException("audit append returned EOF");
                    }
                    if (written == 0) {
                        if (++zeroProgress > 100) {
                            throw new IOException("audit append made no progress");
                        }
                    } else {
                        zeroProgress = 0;
                    }
                }
                channel.force(true);
            } catch (Throwable appendFailure) {
                try {
                    channel.truncate(originalSize);
                    channel.force(true);
                } catch (Throwable ignoreTruncate) {
                    // 若磁盘故障连截断都失败，下次 repairTail 会裁掉残缺尾部行。
                }
                throw appendFailure;
            } finally {
                channel.close();
            }
            return true;
        } catch (Throwable failure) {
            warn("写入人工核对审计文件失败: file=" + target.getFileName()
                    + " 原因=" + failure.getMessage());
            return false;
        }
    }

    private static int writeStep(Path target, FileChannel channel, ByteBuffer buffer) throws IOException {
        WriteInterceptor interceptor = testInterceptor;
        if (interceptor != null) {
            return interceptor.write(target, channel, buffer);
        }
        return channel.write(buffer);
    }

    private Set<String> readKeys(Path file) {
        Set<String> keys = new LinkedHashSet<String>();
        try {
            repairTail(file);
            if (!Files.exists(file)) {
                return keys;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String key = extractKey(line);
                if (key != null) {
                    keys.add(key);
                }
            }
        } catch (Throwable failure) {
            warn("读取人工审计幂等键失败: file=" + file.getFileName()
                    + " 原因=" + failure.getMessage());
        }
        return keys;
    }

    private static String extractKey(String line) {
        if (line == null) {
            return null;
        }
        String id = null;
        String phase = null;
        String key = null;
        for (String token : line.split("\t")) {
            if (token.startsWith("key=")) {
                key = token.substring("key=".length());
            } else if (token.startsWith("id=")) {
                id = token.substring("id=".length());
            } else if (token.startsWith("phase=")) {
                phase = token.substring("phase=".length());
            }
        }
        if (key != null && !key.isEmpty()) {
            return key;
        }
        if (id != null && phase != null) {
            return id + "#" + phase;
        }
        return null;
    }

    private void removePendingLocked(String key) {
        Path pending = pendingPath();
        try {
            repairTail(pending);
            if (!Files.exists(pending)) {
                return;
            }
            List<String> lines = Files.readAllLines(pending, StandardCharsets.UTF_8);
            List<String> remaining = new ArrayList<String>();
            for (String line : lines) {
                if (line == null || line.trim().isEmpty()) {
                    continue;
                }
                if (!key.equals(extractKey(line))) {
                    remaining.add(line);
                }
            }
            writePendingRemainingLocked(remaining);
        } catch (Throwable failure) {
            warn("清理人工审计 pending 失败: key=" + key + " 原因=" + failure.getMessage());
        }
    }

    private void writePendingRemainingLocked(List<String> lines) {
        Path pending = pendingPath();
        try {
            if (lines == null || lines.isEmpty()) {
                Files.deleteIfExists(pending);
                return;
            }
            ensureParent(pending);
            Path temp = pending.resolveSibling(pending.getFileName().toString() + ".tmp");
            StringBuilder builder = new StringBuilder();
            for (String line : lines) {
                builder.append(line);
                if (!line.endsWith("\n")) {
                    builder.append('\n');
                }
            }
            byte[] bytes = builder.toString().getBytes(StandardCharsets.UTF_8);
            FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            try {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    int written = writeStep(temp, channel, buffer);
                    if (written <= 0) {
                        throw new IOException("pending rewrite made no progress");
                    }
                }
                channel.force(true);
            } finally {
                channel.close();
            }
            try {
                Files.move(temp, pending, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, pending, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Throwable failure) {
            warn("重写人工审计 pending 失败: " + failure.getMessage());
        }
    }

    private static void ensureParent(Path file) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null && !Files.isDirectory(parent)) {
            Files.createDirectories(parent);
        }
    }

    /** 裁掉上次崩溃/短写遗留的未以换行结尾的半行，确保后续追加不会产生截断字段。 */
    private static void repairTail(Path file) throws IOException {
        if (!Files.exists(file)) {
            return;
        }
        FileChannel channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            long size = channel.size();
            if (size <= 0L) {
                return;
            }
            ByteBuffer one = ByteBuffer.allocate(1);
            channel.read(one, size - 1L);
            one.flip();
            if (one.hasRemaining() && one.get(0) == '\n') {
                return;
            }
            long pos = size - 1L;
            long truncateTo = 0L;
            while (pos >= 0L) {
                one.clear();
                channel.read(one, pos);
                one.flip();
                if (one.hasRemaining() && one.get(0) == '\n') {
                    truncateTo = pos + 1L;
                    break;
                }
                pos--;
            }
            channel.truncate(truncateTo);
            channel.force(true);
        } finally {
            channel.close();
        }
    }

    private static String sanitize(String value) {
        if (value == null) {
            return "null";
        }
        String clean = value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
        if (clean.length() > 512) {
            clean = clean.substring(0, 512);
        }
        return clean;
    }

    private void warn(String message) {
        if (logger != null) {
            logger.warning(message);
        }
    }
}
