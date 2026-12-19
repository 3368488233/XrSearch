package com.xrsearch.storage;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.logging.Logger;

/**
 * 使用 r4（8b4e6c4）真实 ClaimJournal 编译类加载指定 WAL：
 * - 输出旧版解析出的 pendingClaims 数量与状态；
 * - 模拟旧版恢复遇到 PAID 会调用 Vault.deposit 的次数（仅计数，不接触真实经济）；
 * - 执行旧版 compact 后检查文件是否仍残留 PAID 行。
 */
public final class RollbackLegacyProbe {
    private RollbackLegacyProbe() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            throw new IllegalArgumentException("usage: RollbackLegacyProbe <claims.journal>");
        }
        File file = new File(args[0]);
        ClaimJournal journal = new ClaimJournal(file, Logger.getLogger("legacy-r4-probe"));
        List<ClaimJournal.ClaimRecord> pending = journal.pending();
        int depositCalls = 0;
        StringBuilder states = new StringBuilder();
        for (ClaimJournal.ClaimRecord record : pending) {
            if (states.length() > 0) {
                states.append(',');
            }
            states.append(record.operationId).append(':').append(record.state.name());
            if (record.state == ClaimJournal.State.PAID
                    || record.state == ClaimJournal.State.WITHDRAWING) {
                depositCalls++;
            }
        }
        journal.compact();
        String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        boolean containsPaid = false;
        boolean containsRefunded = false;
        for (String line : content.split("\n")) {
            String[] parts = line.split("\t");
            if (parts.length >= 6 && "PAID".equals(parts[5])) {
                containsPaid = true;
            }
            if (parts.length >= 6 && "REFUNDED".equals(parts[5])) {
                containsRefunded = true;
            }
        }
        System.out.println("LEGACY_PENDING=" + pending.size());
        System.out.println("LEGACY_PENDING_STATES=" + states);
        System.out.println("LEGACY_DEPOSIT_CALLS=" + depositCalls);
        System.out.println("FILE_CONTAINS_PAID=" + containsPaid);
        System.out.println("FILE_CONTAINS_REFUNDED=" + containsRefunded);
    }
}
