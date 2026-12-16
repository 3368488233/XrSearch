package com.xrsearch.search;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** 关服落盘超时应急 dump 与下次启动提示恢复。 */
class PersistenceRecoveryTest {

    private static Logger capturingLogger(final List<String> logs) {
        Logger logger = Logger.getLogger("xrs-recovery-" + UUID.randomUUID());
        logger.setUseParentHandlers(false);
        logger.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                logs.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        return logger;
    }

    @Test
    void emergencyDumpWritesRecoveryFileAndNextLoadWarns(@TempDir Path dir) throws Exception {
        File pointsFile = new File(dir.toFile(), "points.yml");
        PointRepository repo = new PointRepository();
        SearchPoint point = new SearchPoint("world", 10, 64, -3, "civilian");
        point.setTier("rare");
        point.setEnabled(false);
        repo.put(point.key(), point);
        repo.virtualPut("ce:demo", "civilian");
        List<String> logs = new ArrayList<String>();
        Logger first = capturingLogger(logs);
        SearchPersistence persistence = new SearchPersistence(first, pointsFile, repo,
                new FallbackCooldownStore());
        File recovery = persistence.dumpEmergency();
        assertNotNull(recovery);
        assertEquals("points-recovery.yml", recovery.getName());
        assertTrue(recovery.isFile());
        YamlConfiguration written = YamlConfiguration.loadConfiguration(recovery);
        assertEquals(1, written.getList("points").size());
        assertEquals("civilian", written.getString("virtual-tables.ce:demo"));
        assertFalse(pointsFile.exists(), "应急文件不能覆盖正式 points.yml");

        // 模拟下次启动：新持久化层加载时发现应急文件并给出恢复提示，且不自动覆盖正式文件
        List<String> secondLogs = new ArrayList<String>();
        PointRepository nextRepo = new PointRepository();
        SearchPersistence next = new SearchPersistence(capturingLogger(secondLogs), pointsFile,
                nextRepo, new FallbackCooldownStore());
        next.load();
        boolean warned = false;
        for (String line : secondLogs) {
            if (line != null && line.contains("应急点位文件") && line.contains("points-recovery.yml")
                    && line.contains("恢复")) {
                warned = true;
            }
        }
        assertTrue(warned, "下次启动必须提示存在应急点位文件: " + secondLogs);
        assertFalse(pointsFile.exists(), "加载不能自动改变正式 points.yml");
        assertTrue(recovery.isFile());
    }
}
