package com.xrsearch.storage;

import java.io.File;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 领奖/扣费写前日志（WAL，P0-03）。
 * <p>
 * 每条记录按阶段追加并 force 到磁盘：BEGIN（已持久化占位与唯一 operationId）→
 * PAID（已扣费）→ AWARDED（物品已可见/已发放）→ COMMITTED（冷却与一次性标记已提交）。
 * 崩溃恢复时：AWARDED 未 COMMITTED 必须补写冷却；PAID 未 AWARDED 必须退款并回滚；
 * COMMITTED 的记录绝不重复发奖或重复扣费。
 */
public final class ClaimJournal {

    public enum State { BEGIN, PAID, AWARDED, COMMITTED, ROLLED_BACK }

    public static final class ClaimRecord {
        public final String operationId;
        public final UUID owner;
        public final String pointKey;
        public final long lootTime;
        public final double cost;
        public final State state;

        ClaimRecord(String operationId, UUID owner, String pointKey, long lootTime,
                    double cost, State state) {
            this.operationId = operationId;
            this.owner = owner;
            this.pointKey = pointKey;
            this.lootTime = lootTime;
            this.cost = cost;
            this.state = state;
        }
    }

    private final File file;
    private final Logger logger;
    private final Map<String, ClaimRecord> latest = new LinkedHashMap<String, ClaimRecord>();
    private int appends = 0;

    public ClaimJournal(File file, Logger logger) {
        this.file = file;
        this.logger = logger;
        reload();
    }

    private synchronized void reload() {
        latest.clear();
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                ClaimRecord record = parse(line);
                if (record != null) {
                    latest.put(record.operationId, record);
                }
            }
            // 已终态记录在恢复完成后压缩掉，避免日志无限增长。
            compact();
        } catch (Throwable failure) {
            warn("读取领奖 WAL 失败: " + failure.getMessage());
        }
    }

    public synchronized boolean begin(String operationId, UUID owner, String pointKey,
                                      long lootTime, double cost) {
        if (operationId == null || owner == null || pointKey == null) {
            return false;
        }
        ClaimRecord existing = latest.get(operationId);
        if (existing != null) {
            return existing.state != State.ROLLED_BACK;
        }
        return append(new ClaimRecord(operationId, owner, pointKey, lootTime, cost, State.BEGIN));
    }

    public synchronized boolean mark(String operationId, State state) {
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state == State.COMMITTED
                || existing.state == State.ROLLED_BACK) {
            return existing != null && existing.state == State.COMMITTED;
        }
        if (state.ordinal() < existing.state.ordinal() && state != State.ROLLED_BACK) {
            return true;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, state);
        return append(next);
    }

    public synchronized boolean commit(String operationId, long lootTime) {
        ClaimRecord existing = latest.get(operationId);
        if (existing == null || existing.state == State.ROLLED_BACK) {
            return false;
        }
        if (existing.state == State.COMMITTED) {
            return true;
        }
        ClaimRecord next = new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                lootTime, existing.cost, State.COMMITTED);
        return append(next);
    }

    public synchronized boolean rollback(String operationId) {
        ClaimRecord existing = latest.get(operationId);
        if (existing == null) {
            return true;
        }
        if (existing.state == State.COMMITTED) {
            return false;
        }
        return append(new ClaimRecord(existing.operationId, existing.owner, existing.pointKey,
                existing.lootTime, existing.cost, State.ROLLED_BACK));
    }

    /** 尚未到终态（COMMITTED/ROLLED_BACK）的操作，供启动恢复与测试。 */
    public synchronized List<ClaimRecord> pending() {
        List<ClaimRecord> result = new ArrayList<ClaimRecord>();
        for (ClaimRecord record : latest.values()) {
            if (record.state != State.COMMITTED && record.state != State.ROLLED_BACK) {
                result.add(record);
            }
        }
        return result;
    }

    public synchronized ClaimRecord find(String operationId) {
        return operationId == null ? null : latest.get(operationId);
    }

    public synchronized int pendingCount() {
        return pending().size();
    }

    public synchronized void compact() {
        if (file == null) {
            return;
        }
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                parent.mkdirs();
            }
            StringBuilder builder = new StringBuilder();
            for (ClaimRecord record : latest.values()) {
                if (record.state == State.COMMITTED || record.state == State.ROLLED_BACK) {
                    continue;
                }
                builder.append(encode(record)).append('\n');
            }
            File temp = new File(file.getParentFile(), file.getName() + ".tmp");
            Files.write(temp.toPath(), builder.toString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(temp.toPath(), file.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            appends = latest.size();
        } catch (Throwable failure) {
            warn("压缩领奖 WAL 失败: " + failure.getMessage());
        }
    }

    private boolean append(ClaimRecord record) {
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                warn("无法创建领奖 WAL 目录: " + parent.getAbsolutePath());
                return false;
            }
            byte[] bytes = (encode(record) + "\n").getBytes(StandardCharsets.UTF_8);
            java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND);
            try {
                channel.write(java.nio.ByteBuffer.wrap(bytes));
                channel.force(true);
            } finally {
                channel.close();
            }
            latest.put(record.operationId, record);
            appends++;
            if (appends > 512) {
                compact();
            }
            return true;
        } catch (Throwable failure) {
            warn("追加领奖 WAL 失败: " + failure.getMessage());
            return false;
        }
    }

    private static String encode(ClaimRecord record) {
        try {
            return record.operationId + "\t" + record.owner + "\t"
                    + URLEncoder.encode(record.pointKey, "UTF-8")
                    + "\t" + record.lootTime + "\t" + record.cost + "\t" + record.state.name();
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static ClaimRecord parse(String line) {
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        String[] parts = line.split("\t");
        if (parts.length != 6) {
            return null;
        }
        try {
            String operationId = parts[0];
            if (operationId.isEmpty() || operationId.length() > 96) {
                return null;
            }
            UUID owner = UUID.fromString(parts[1]);
            String pointKey = URLDecoder.decode(parts[2], "UTF-8");
            long lootTime = Long.parseLong(parts[3]);
            double cost = Double.parseDouble(parts[4]);
            State state = State.valueOf(parts[5]);
            return new ClaimRecord(operationId, owner, pointKey, lootTime, cost, state);
        } catch (Throwable malformed) {
            return null;
        }
    }

    private void warn(String message) {
        if (logger != null) {
            logger.warning(message);
        }
    }
}
