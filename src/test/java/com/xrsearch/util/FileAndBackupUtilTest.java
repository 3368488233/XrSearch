package com.xrsearch.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 原子写与路径安全；全部使用临时目录，不接触服务器文件。 */
class FileAndBackupUtilTest {

    @TempDir
    Path tempDir;

    @Test
    void saveTextReplacesFileAndLeavesNoTempFile() throws Exception {
        File target = tempDir.resolve("data.yml").toFile();
        FileUtil.saveText("first", target);
        FileUtil.saveText("第二版", target);
        byte[] bytes = Files.readAllBytes(target.toPath());
        assertArrayEquals("第二版".getBytes(StandardCharsets.UTF_8), bytes);
        File[] leftovers = tempDir.toFile().listFiles((dir, name) -> name.endsWith(".tmp"));
        assertTrue(leftovers == null || leftovers.length == 0);
    }

    @Test
    void saveTextSupportsVeryShortFileName() throws Exception {
        File target = tempDir.resolve("a").toFile();
        FileUtil.saveText("ok", target);
        assertEquals("ok", new String(Files.readAllBytes(target.toPath()), StandardCharsets.UTF_8));
    }

    @Test
    void backupNamesRejectTraversalAndSeparators() {
        assertTrue(BackupUtil.isSafeName("20261215-223000"));
        assertTrue(BackupUtil.isSafeName("backup_1.2"));
        assertFalse(BackupUtil.isSafeName(null));
        assertFalse(BackupUtil.isSafeName(""));
        assertFalse(BackupUtil.isSafeName("."));
        assertFalse(BackupUtil.isSafeName(".."));
        assertFalse(BackupUtil.isSafeName("../config"));
        assertFalse(BackupUtil.isSafeName("a/b"));
        assertFalse(BackupUtil.isSafeName("a\\b"));
        assertFalse(BackupUtil.isSafeName("备份"));
    }
}