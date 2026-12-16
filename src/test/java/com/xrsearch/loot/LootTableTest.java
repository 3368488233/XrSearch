package com.xrsearch.loot;

import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.testsupport.FakeBukkit;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 战利品表：YAML 加载校验、保存回环、品质倍率、权限判定与列表边界。 */
class LootTableTest {

    @BeforeAll
    static void installBukkit() {
        FakeBukkit.install();
    }

    @AfterAll
    static void restoreBukkit() {
        FakeBukkit.uninstall();
    }

    private static File write(Path dir, String name, String body) throws Exception {
        File file = dir.resolve(name).toFile();
        Files.write(file.toPath(), body.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static SettingsSnapshot snapshot() throws Exception {
        Settings settings = new Settings(null);
        Constructor<SettingsSnapshot> constructor = SettingsSnapshot.class
                .getDeclaredConstructor(org.bukkit.plugin.java.JavaPlugin.class, Settings.class);
        constructor.setAccessible(true);
        return constructor.newInstance(null, settings);
    }

    private static Player player(final Map<String, Boolean> perms) {
        return (Player) Proxy.newProxyInstance(LootTableTest.class.getClassLoader(),
                new Class<?>[]{Player.class}, (proxy, method, args) -> {
                    String name = method.getName();
                    if ("hasPermission".equals(name) && args != null && args.length == 1) {
                        Boolean allowed = perms.get(String.valueOf(args[0]));
                        return allowed == null ? Boolean.FALSE : allowed;
                    }
                    if ("getName".equals(name)) return "Tester";
                    if (method.getReturnType() == boolean.class) return Boolean.FALSE;
                    if (method.getReturnType() == int.class) return 0;
                    return null;
                });
    }

    @Test
    void loadFullConfiguration(@TempDir Path dir) throws Exception {
        File file = write(dir, "demo.yml",
                "display-name: '&6演示表'\n"
                        + "enabled: false\n"
                        + "reset-time: 2h\n"
                        + "global: true\n"
                        + "auto-loot: true\n"
                        + "auto-name: true\n"
                        + "break-block: true\n"
                        + "round-down: true\n"
                        + "cost: 12.5\n"
                        + "min-rolls: 2\n"
                        + "max-rolls: 4\n"
                        + "search-time: 4.5\n"
                        + "collection-chance: 150\n"
                        + "permission: '  xrsearch.demo  '\n"
                        + "sound: '  block.chest.open  '\n"
                        + "money: 3.5\n"
                        + "exp: 20\n"
                        + "collections:\n"
                        + "- demo\n"
                        + "- other\n"
                        + "- OTHER\n"
                        + "- '  '\n"
                        + "commands:\n"
                        + "- '  say hi  '\n"
                        + "- '  '\n"
                        + "messages:\n"
                        + "- '欢迎'\n"
                        + "conditions:\n"
                        + "- 'permission:xrsearch.use'\n"
                        + "- 'permission:xrsearch.use'\n"
                        + "quality-speeds:\n"
                        + "  epic%2Edrop: 2.5\n"
                        + "  common: 0.01\n"
                        + "  bad: not-a-number\n"
                        + "entries:\n"
                        + "- id: e1\n"
                        + "  money: 5\n"
                        + "  weight: 3\n"
                        + "  chance: 50\n"
                        + "  min-amount: 2\n"
                        + "  max-amount: 5\n"
                        + "  command: 'say %player%'\n"
                        + "  exp: 4\n"
                        + "  rarity: EPIC\n"
                        + "  permission: 'xrsearch.vip'\n"
                        + "  display-name: '&b测试'\n"
                        + "  lore:\n"
                        + "  - '&7第一行'\n"
                        + "  - '&7第二行'\n"
                        + "  auto-enchant: true\n"
                        + "- id: e2\n"
                        + "  money: 1\n"
                        + "  tier: auto\n");
        LootTable table = LootTable.load(file);
        assertEquals("demo", table.getName());
        assertEquals("&6演示表", table.getDisplayName());
        assertFalse(table.isEnabled());
        assertEquals(7200000L, table.getResetMillis());
        assertTrue(table.isGlobal());
        assertTrue(table.isAutoLoot());
        assertTrue(table.isAutoName());
        assertTrue(table.isBreakBlock());
        assertTrue(table.isRoundDown());
        assertEquals(12.5D, table.getCost(), 0.0001D);
        assertEquals(2, table.getMinRolls());
        assertEquals(4, table.getMaxRolls());
        assertEquals(4500L, table.getSearchMillis());
        assertEquals(100.0D, table.getCollectionChance(), 0.0001D); // 150 被钳制
        assertEquals("xrsearch.demo", table.getPermission());
        assertEquals("  block.chest.open  ", table.getSound());
        assertEquals(3.5D, table.getMoney(), 0.0001D);
        assertEquals(20, table.getExp());
        // 自引用/空白/重复项被清洗
        assertEquals(Arrays.asList("other"), table.getCollections());
        assertEquals(Arrays.asList("say hi"), table.getCommands());
        assertEquals(Arrays.asList("欢迎"), table.getMessages());
        assertEquals(2, table.getConditions().size());
        assertTrue(table.getConditions().contains("permission:xrsearch.use"));
        assertTrue(table.hasQualitySpeeds());
        assertEquals(2, table.getEntries().size());
        LootEntry first = table.getEntry(0);
        assertNotNull(first);
        assertEquals("e1", first.getId());
        assertEquals(3.0D, first.getWeight(), 0.0001D);
        assertEquals(50.0D, first.getChance(), 0.0001D);
        assertEquals(2, first.getMinAmount());
        assertEquals(5, first.getMaxAmount());
        assertEquals("say %player%", first.getCommand());
        assertEquals(4, first.getExp());
        assertEquals("EPIC", first.getRarity());
        assertEquals("xrsearch.vip", first.getPermission());
        assertEquals("&b测试", first.getDisplayName());
        assertEquals(2, first.getLore().size());
        assertTrue(first.isAutoEnchant());
        assertTrue(table.getEntry(1).isAutoTier());
        assertNull(table.getEntry(-1));
        assertNull(table.getEntry(99));
        assertTrue(table.coloredName().contains("演示表"));
        assertTrue(table.plainName().contains("演示表"));
    }

    @Test
    void loadHandlesLegacyNestedQualityKeysAndDefaults(@TempDir Path dir) throws Exception {
        File file = write(dir, "legacy_quality.yml",
                "quality-speeds:\n"
                        + "  epic:\n"
                        + "    drop: 3.0\n"
                        + "entries:\n"
                        + "- money: 1\n");
        LootTable table = LootTable.load(file);
        assertEquals("legacy_quality", table.getName());
        assertEquals("&flegacy_quality", table.getDisplayName());
        assertTrue(table.isEnabled());
        assertEquals(300000L, table.getResetMillis());
        assertEquals(1, table.getMinRolls());
        assertEquals(1, table.getMaxRolls());
        assertEquals(-1L, table.getSearchMillis());
        assertEquals(25.0D, table.getCollectionChance(), 0.0001D);
        assertEquals(0.0D, table.getCost(), 0.0001D);
        SettingsSnapshot settings = snapshot();
        assertEquals(3.0D, table.qualityMultiplier("EPIC.DROP", settings), 0.0001D);
        assertEquals(3.0D, table.qualityMultiplier("epic.drop", settings), 0.0001D);
        assertEquals(1.0D, table.qualityMultiplier("MISSING", settings), 0.0001D);
        assertEquals(1.0D, table.qualityMultiplier(null, settings), 0.0001D);
        assertEquals(1.0D, table.qualityMultiplier("COMMON", settings), 0.0001D);

        // 表自身 quality-speeds 覆盖优先于全局；未配置的品质回退全局
        table.getEntries().clear();
        File override = write(dir, "override.yml",
                "quality-speeds:\n  rare: 2.0\nentries:\n- money: 1\n");
        LootTable overridden = LootTable.load(override);
        assertEquals(2.0D, overridden.qualityMultiplier("RARE", settings), 0.0001D);
        assertEquals(1.0D, overridden.qualityMultiplier("COMMON", settings), 0.0001D);
    }

    @Test
    void loadRejectsBrokenFiles(@TempDir Path dir) throws Exception {
        File zero = write(dir, "zero.yml", "");
        assertThrows(IllegalArgumentException.class, () -> LootTable.load(zero));

        File empty = write(dir, "empty.yml", "# only comment\n");
        assertThrows(IllegalArgumentException.class, () -> LootTable.load(empty));

        File entriesNotList = write(dir, "badlist.yml", "entries: not-a-list\n");
        assertThrows(IllegalArgumentException.class, () -> LootTable.load(entriesNotList));

        File mixedEntries = write(dir, "mixed.yml", "entries:\n- money: 1\n- not-a-map\n");
        assertThrows(IllegalArgumentException.class, () -> LootTable.load(mixedEntries));

        File allInvalid = write(dir, "invalid.yml", "entries:\n- weight: 1\n");
        assertThrows(IllegalArgumentException.class, () -> LootTable.load(allInvalid));

        // forcedName 覆盖文件名
        File forced = write(dir, "whatever.yml", "entries:\n- money: 1\n");
        LootTable table = LootTable.load(forced, "  forced_name  ");
        assertEquals("forced_name", table.getName());
    }

    @Test
    void loadTruncatesOversizedEntryList(@TempDir Path dir) throws Exception {
        StringBuilder body = new StringBuilder("entries:\n");
        for (int i = 0; i < LootTable.MAX_ENTRIES + 20; i++) {
            body.append("- money: 1\n");
        }
        File file = write(dir, "many.yml", body.toString());
        LootTable table = LootTable.load(file);
        assertEquals(LootTable.MAX_ENTRIES, table.getEntries().size());
        assertTrue(table.isFull());
        // 已满后 addEntry / addEntryAt 静默拒绝
        table.addEntry(new LootEntry());
        assertFalse(table.addEntryAt(0, new LootEntry()));
        assertEquals(LootTable.MAX_ENTRIES, table.getEntries().size());
    }

    @Test
    void saveAndReloadRoundTrip(@TempDir Path dir) throws Exception {
        LootTable table = new LootTable("roundtrip");
        table.setDisplayName("&e往返测试");
        table.setEnabled(false);
        table.setGlobal(true);
        table.setAutoLoot(true);
        table.setBreakBlock(true);
        table.setRoundDown(true);
        table.setCost(3.25D);
        table.setMinRolls(2);
        table.setMaxRolls(5);
        table.setResetMillis(90000L);
        table.setSearchMillis(1500L);
        table.setPermission("xrsearch.roundtrip");
        table.setMoney(4.5D);
        table.setExp(8);
        table.addCollection("child_a");
        assertFalse(table.addCollection("child_a"));
        assertFalse(table.addCollection("roundtrip"));
        assertFalse(table.addCollection(""));
        assertTrue(table.addCollection("child_b"));
        assertTrue(table.addCommandValue("say roundtrip"));
        assertFalse(table.addCommandValue("  "));
        assertTrue(table.addMessage("完成"));
        assertTrue(table.addCondition("permission:xrsearch.use"));
        assertFalse(table.addCondition("PERMISSION:xrsearch.use"));

        Map<String, Object> map = new HashMap<String, Object>();
        map.put("id", "cmd1");
        map.put("weight", 2.0D);
        map.put("chance", 75.0D);
        map.put("command", "say %player%");
        map.put("money", 6.0D);
        map.put("exp", 9);
        map.put("permission", "xrsearch.child");
        map.put("rarity", "RARE");
        map.put("auto-enchant", true);
        map.put("display-name", "&d奖励");
        map.put("lore", Arrays.asList("&7说明"));
        map.put("ce-item", "namespace:item");
        LootEntry commandEntry = LootEntry.deserialize(map);
        table.addEntryAt(0, commandEntry);
        assertFalse(table.addEntryAt(0, null));

        LootEntry itemEntry = new LootEntry(new ItemStack(Material.DIAMOND, 2));
        itemEntry.setAutoTier(true);
        table.addEntry(itemEntry);
        // 品质覆盖键含点号也要正确写入并还原
        LootTable withQuality = LootTable.load(write(dir, "q.yml",
                "quality-speeds:\n  epic%2Ex: 4.0\nentries:\n- money: 1\n"));
        table.getEntries().add(new LootEntry(new ItemStack(Material.STONE, 1)));

        File out = dir.resolve("roundtrip.yml").toFile();
        table.save(out);
        LootTable loaded = LootTable.load(out);
        assertEquals("roundtrip", loaded.getName());
        assertEquals("&e往返测试", loaded.getDisplayName());
        assertFalse(loaded.isEnabled());
        assertTrue(loaded.isGlobal());
        assertTrue(loaded.isAutoLoot());
        assertTrue(loaded.isBreakBlock());
        assertTrue(loaded.isRoundDown());
        assertEquals(3.25D, loaded.getCost(), 0.0001D);
        assertEquals(2, loaded.getMinRolls());
        assertEquals(5, loaded.getMaxRolls());
        assertEquals(90000L, loaded.getResetMillis());
        assertEquals(1500L, loaded.getSearchMillis());
        assertEquals("xrsearch.roundtrip", loaded.getPermission());
        assertEquals(4.5D, loaded.getMoney(), 0.0001D);
        assertEquals(8, loaded.getExp());
        assertTrue(loaded.getCollections().contains("child_a"));
        assertTrue(loaded.getCollections().contains("child_b"));
        assertEquals(1, loaded.getCommands().size());
        assertEquals(1, loaded.getMessages().size());
        assertEquals(1, loaded.getConditions().size());
        assertEquals(3, loaded.getEntries().size());
        LootEntry loadedCmd = loaded.getEntry(0);
        assertEquals("cmd1", loadedCmd.getId());
        assertEquals(2.0D, loadedCmd.getWeight(), 0.0001D);
        assertEquals(75.0D, loadedCmd.getChance(), 0.0001D);
        assertEquals("say %player%", loadedCmd.getCommand());
        assertEquals(6.0D, loadedCmd.getMoney(), 0.0001D);
        assertEquals(9, loadedCmd.getExp());
        assertEquals("xrsearch.child", loadedCmd.getPermission());
        assertEquals("RARE", loadedCmd.getRarity());
        assertTrue(loadedCmd.isAutoEnchant());
        assertEquals("&d奖励", loadedCmd.getDisplayName());
        assertEquals(Arrays.asList("&7说明"), loadedCmd.getLore());
        assertEquals("namespace:item", loadedCmd.getCraftEngineItem());
        LootEntry loadedItem = loaded.getEntry(1);
        assertTrue(loadedItem.isAutoTier());
        assertEquals(Material.DIAMOND, loadedItem.getItem().getType());
        assertEquals(2, loadedItem.getItem().getAmount());

        File qualityOut = dir.resolve("q_saved.yml").toFile();
        withQuality.save(qualityOut);
        LootTable reloadedQuality = LootTable.load(qualityOut);
        assertEquals(4.0D, reloadedQuality.qualityMultiplier("EPIC.X", snapshot()), 0.0001D);
    }

    @Test
    void listMutationAndBounds(@TempDir Path dir) {
        LootTable table = new LootTable("listops");
        // 子奖池操作与上限
        assertTrue(table.addCollection("a"));
        assertTrue(table.addCollection("b"));
        assertTrue(table.replaceCollection("a", "c"));
        assertFalse(table.replaceCollection("c", "c"));
        assertFalse(table.replaceCollection(null, "x"));
        assertFalse(table.replaceCollection("c", null));
        assertTrue(table.removeCollection("b"));
        assertFalse(table.removeCollection("missing"));
        assertFalse(table.removeCollection(null));
        for (int i = 0; i < 70; i++) {
            table.addCollection("c" + i);
        }
        assertEquals(64, table.getCollections().size());
        assertFalse(table.addCollection("overflow"));
        assertFalse(table.addCollection(rep(65, "x")));

        for (int i = 0; i < RollResult.MAX_COMMANDS + 5; i++) {
            table.addCommandValue("say " + i);
        }
        assertEquals(RollResult.MAX_COMMANDS, table.getCommands().size());
        assertFalse(table.addCommandValue(rep(8193, "x")));
        for (int i = 0; i < RollResult.MAX_MESSAGES + 5; i++) {
            table.addMessage("msg " + i);
        }
        assertEquals(RollResult.MAX_MESSAGES, table.getMessages().size());
        assertFalse(table.addMessage(rep(4097, "x")));
        for (int i = 0; i < 135; i++) {
            table.addCondition("p" + i);
        }
        assertEquals(128, table.getConditions().size());
        assertFalse(table.addCondition(rep(513, "x")));

        // 条目增删边界
        LootEntry e = new LootEntry(new ItemStack(Material.STONE, 1));
        LootEntry bold = new LootEntry(new ItemStack(Material.STONE, 1));
        table.addEntry(e);
        table.addEntry(null);
        assertTrue(table.addEntryAt(99, bold));
        assertEquals(2, table.getEntries().size());
        table.removeEntry(-1);
        table.removeEntry(99);
        assertEquals(2, table.getEntries().size());
        assertEquals(e, table.removeEntry(0));
        assertEquals(1, table.getEntries().size());

        // setter 钳制
        table.setCost(Double.NaN);
        assertEquals(0.0D, table.getCost(), 0.0001D);
        table.setCost(-5.0D);
        assertEquals(0.0D, table.getCost(), 0.0001D);
        table.setMoney(Double.MAX_VALUE);
        assertEquals(RollResult.MAX_MONEY, table.getMoney(), 0.0001D);
        table.setExp(-1);
        assertEquals(0, table.getExp());
        table.setExp(Integer.MAX_VALUE);
        assertEquals(1000000, table.getExp());
        table.setResetMillis(-100L);
        assertEquals(-1L, table.getResetMillis());
        table.setResetMillis(Long.MAX_VALUE);
        assertEquals(315360000000L, table.getResetMillis());
        table.setSearchMillis(-100L);
        assertEquals(-1L, table.getSearchMillis());
        table.setSearchMillis(Long.MAX_VALUE);
        assertEquals(86400000L, table.getSearchMillis());
        table.setPermission(null);
        assertEquals("", table.getPermission());
        table.setPermission(rep(200, "x"));
        assertEquals(128, table.getPermission().length());
        table.setDisplayName(null);
        assertEquals("", table.getDisplayName());
        table.setDisplayName(rep(300, "x"));
        assertEquals(256, table.getDisplayName().length());

        // safeName
        assertEquals("loot", LootTable.safeName(null));
        assertEquals("loot", LootTable.safeName("!!!"));
        assertEquals("abc_def-123", LootTable.safeName("ABC Def-123!@#"));
        assertEquals(64, LootTable.safeName(rep(100, "x")).length());
    }

    @Test
    void isAvailableToChecksPermissionAndConditions(@TempDir Path dir) throws Exception {
        LootTable table = LootTable.load(write(dir, "avail.yml", "entries:\n- money: 1\n"));
        assertTrue(table.isAvailableTo(null));
        assertTrue(table.isAvailableTo(player(new HashMap<String, Boolean>())));
        table.setPermission("xrsearch.use");
        assertFalse(table.isAvailableTo(null));
        Map<String, Boolean> perms = new HashMap<String, Boolean>();
        perms.put("xrsearch.use", Boolean.TRUE);
        Player allowed = player(perms);
        assertTrue(table.isAvailableTo(allowed));
        assertFalse(table.isAvailableTo(player(new HashMap<String, Boolean>())));

        // 权限满足但条件不满足时也拒绝；没有玩家上下文时条件表拒绝
        table.setPermission("");
        table.addCondition("permission:xrsearch.condition");
        assertFalse(table.isAvailableTo(null));
        assertFalse(table.isAvailableTo(allowed));
        perms.put("xrsearch.condition", Boolean.TRUE);
        assertTrue(table.isAvailableTo(allowed));
    }

    @Test
    void effectiveSearchMillisUsesTableOrGlobalDefault(@TempDir Path dir) throws Exception {
        SettingsSnapshot settings = snapshot();
        LootTable table = new LootTable("duration");
        table.setSearchMillis(4321L);
        assertEquals(4321L, table.effectiveSearchMillis(settings));
        table.setSearchMillis(-1L);
        assertEquals(settings.defaultSearchMillis, table.effectiveSearchMillis(settings));
        table.setSearchMillis(0L);
        assertEquals(0L, table.effectiveSearchMillis(settings));
    }

    private static String rep(int count, String unit) {
        StringBuilder builder = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(unit);
        }
        return builder.toString();
    }
}
