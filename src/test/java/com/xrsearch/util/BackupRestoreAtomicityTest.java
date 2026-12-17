package com.xrsearch.util;

import com.xrsearch.XrSearchContext;
import com.xrsearch.testsupport.TestFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** P1-09：备份恢复先校验后替换，失败必须回滚已替换文件，不得留下半恢复状态。 */
class BackupRestoreAtomicityTest {

    @Test
    void restoreFailureMidwayRollsBackReplacedFilesAndRemovesNewOnes(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot(null));
        Files.write(dir.resolve("config.yml"), "old-config".getBytes(StandardCharsets.UTF_8));
        // points.yml 故意放成非空目录：恢复在替换完 config.yml / messages.yml 后于此失败
        Path blocker = dir.resolve("points.yml");
        Files.createDirectories(blocker);
        Files.write(blocker.resolve("keep.txt"), "keep".getBytes(StandardCharsets.UTF_8));

        Path backup = dir.resolve("backups").resolve("20260101-000000");
        Files.createDirectories(backup.resolve("loot"));
        Files.write(backup.resolve("config.yml"), "new-config".getBytes(StandardCharsets.UTF_8));
        Files.write(backup.resolve("messages.yml"), "new-messages".getBytes(StandardCharsets.UTF_8));
        Files.write(backup.resolve("points.yml"), "new-points".getBytes(StandardCharsets.UTF_8));
        Files.write(backup.resolve("loot").resolve("civilian.yml"), "new-loot".getBytes(StandardCharsets.UTF_8));

        assertFalse(BackupUtil.restore(plugin, "20260101-000000"), "中途失败必须返回 false");
        assertEquals("old-config", new String(Files.readAllBytes(dir.resolve("config.yml")), StandardCharsets.UTF_8),
                "已替换的旧文件必须回滚到原内容");
        assertFalse(Files.exists(dir.resolve("messages.yml")), "失败前新创建的目标必须删除");
        assertFalse(Files.exists(dir.resolve("loot").resolve("civilian.yml")), "未执行到的文件不应出现");
        assertTrue(Files.isDirectory(blocker) && Files.exists(blocker.resolve("keep.txt")), "阻塞目录不得被破坏");
        Path backups = dir.resolve("backups");
        assertEquals("20260101-000000", BackupUtil.list(plugin).get(0), "隐藏回滚/暂存目录不得出现在备份列表");
        List<String> listed = BackupUtil.list(plugin);
        assertEquals(1, listed.size());
        // 暂存目录必须被清理
        Path[] leftovers = Files.list(dir).filter(p -> p.getFileName().toString().startsWith(".xrs-restore-staging-"))
                .toArray(Path[]::new);
        assertEquals(0, leftovers.length, "暂存目录必须清理");
    }

    @Test
    void restoreRejectsUnsafeNamesAndEmptyBackups(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot(null));
        Files.write(dir.resolve("config.yml"), "keep-me".getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(dir.resolve("backups").resolve("empty"));
        assertFalse(BackupUtil.restore(plugin, "../escape"));
        assertFalse(BackupUtil.restore(plugin, "empty"), "空备份不得清空/改动现有配置");
        assertFalse(BackupUtil.restore(plugin, "missing"));
        assertEquals("keep-me", new String(Files.readAllBytes(dir.resolve("config.yml")), StandardCharsets.UTF_8));
    }

    @Test
    void successfulRestoreReplacesFilesAndKeepsHiddenRollbackCopy(@TempDir Path dir) throws Exception {
        XrSearchContext plugin = TestFixtures.createPlugin(dir, TestFixtures.snapshot(null));
        Files.write(dir.resolve("config.yml"), "old".getBytes(StandardCharsets.UTF_8));
        Path backup = dir.resolve("backups").resolve("b1");
        Files.createDirectories(backup.resolve("loot"));
        Files.write(backup.resolve("config.yml"), "restored".getBytes(StandardCharsets.UTF_8));
        Files.write(backup.resolve("loot").resolve("a.yml"), "table".getBytes(StandardCharsets.UTF_8));
        assertTrue(BackupUtil.restore(plugin, "b1"));
        assertEquals("restored", new String(Files.readAllBytes(dir.resolve("config.yml")), StandardCharsets.UTF_8));
        assertEquals("table", new String(Files.readAllBytes(dir.resolve("loot").resolve("a.yml")), StandardCharsets.UTF_8));
        Path[] rollbacks = Files.list(dir.resolve("backups"))
                .filter(p -> p.getFileName().toString().startsWith(".rollback-b1-")).toArray(Path[]::new);
        assertEquals(1, rollbacks.length, "应保留隐藏回滚副本");
        assertEquals("old", new String(Files.readAllBytes(rollbacks[0].resolve("config.yml")), StandardCharsets.UTF_8));
    }
}
