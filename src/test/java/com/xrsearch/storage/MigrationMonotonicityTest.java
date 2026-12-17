package com.xrsearch.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/** P0-06：YAML 迁移同键保留最大时间、中途失败全量回滚、重复执行幂等。 */
class MigrationMonotonicityTest {
    private static final Logger LOGGER = Logger.getLogger("MigrationTest");

    private static String url() {
        return "jdbc:h2:mem:xrs_mig_" + UUID.randomUUID().toString().replace("-", "")
                + ";DB_CLOSE_DELAY=-1;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE";
    }

    @Test
    void newerDatabaseValueIsNeverOverwrittenByOlderYamlAndRepeatIsIdempotent(@TempDir Path dir) throws Exception {
        UUID uuid = UUID.randomUUID();
        Path legacy = dir.resolve("data.yml");
        String yaml = "players:\n  " + uuid + ":\n    'newer-key': 100\n    'only-yaml': 500\n";
        Files.write(legacy, yaml.getBytes(StandardCharsets.UTF_8));
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url(), "sa", "", "mig_", 2);
        storage.init();
        assertTrue(storage.isAvailable());
        assertTrue(storage.setLastLoot(uuid, "newer-key", 999L));
        assertEquals(2, storage.importFromYaml(legacy.toFile()));
        assertEquals(999L, storage.getLastLoot(uuid, "newer-key"), "较新的数据库冷却不得被旧 YAML 覆盖");
        assertEquals(500L, storage.getLastLoot(uuid, "only-yaml"));
        int again = storage.importFromYaml(legacy.toFile());
        assertEquals(2, again);
        assertEquals(999L, storage.getLastLoot(uuid, "newer-key"));
        assertEquals(500L, storage.getLastLoot(uuid, "only-yaml"));
        storage.close();
    }

    @Test
    void midBatchFailureRollsBackAllRowsAndBatchLog(@TempDir Path dir) throws Exception {
        UUID uuid = UUID.randomUUID();
        StringBuilder longKey = new StringBuilder();
        for (int i = 0; i < 300; i++) longKey.append('k');
        Path legacy = dir.resolve("data.yml");
        String yaml = "players:\n  " + uuid + ":\n    'valid-key': 700\n    '" + longKey + "': 800\n";
        Files.write(legacy, yaml.getBytes(StandardCharsets.UTF_8));
        SqlStorage storage = SqlStorage.forTesting(LOGGER, dir.toFile(), url(), "sa", "", "mig_", 2);
        storage.init();
        assertTrue(storage.isAvailable());
        assertEquals(-1, storage.importFromYaml(legacy.toFile()), "超长键应触发批次失败");
        assertEquals(0L, storage.getLastLoot(uuid, "valid-key"), "失败批次必须全量回滚");
        storage.close();
    }
}
