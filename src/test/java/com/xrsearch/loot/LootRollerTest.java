package com.xrsearch.loot;

import com.xrsearch.testsupport.FakeBukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 抽取引擎：固定种子大样本统计、概率门控、保底/数量边界、子奖池递归与物品拆分。 */
class LootRollerTest {

    private static final Logger LOGGER = Logger.getLogger("LootRollerTest");

    @BeforeAll
    static void installBukkit() {
        FakeBukkit.install();
    }

    @AfterAll
    static void restoreBukkit() {
        FakeBukkit.uninstall();
    }

    private static LootEntry moneyEntry(double weight, double chance, double money) {
        LootEntry entry = new LootEntry();
        entry.setWeight(weight);
        entry.setChance(chance);
        entry.setMoney(money);
        return entry;
    }

    private static LootTable singleRollTable(String name) {
        LootTable table = new LootTable(name);
        table.setMinRolls(1);
        table.setMaxRolls(1);
        return table;
    }

    private static Player player(final String name, final Map<String, Boolean> permissions) {
        return (Player) Proxy.newProxyInstance(LootRollerTest.class.getClassLoader(),
                new Class<?>[]{Player.class}, (proxy, method, args) -> {
                    String methodName = method.getName();
                    if ("getName".equals(methodName)) return name;
                    if ("hasPermission".equals(methodName) && args != null && args.length == 1) {
                        Boolean value = permissions == null ? null : permissions.get(String.valueOf(args[0]));
                        return value == null ? Boolean.FALSE : value;
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0D);
        if (type == float.class) return Float.valueOf(0.0F);
        return null;
    }

    @Test
    void weightedDistributionFallsInsideConfidenceInterval() {
        LootTable table = singleRollTable("weighted");
        table.addEntry(moneyEntry(1.0D, 100.0D, 10.0D));
        table.addEntry(moneyEntry(2.0D, 100.0D, 20.0D));
        table.addEntry(moneyEntry(7.0D, 100.0D, 70.0D));
        LootRoller roller = new LootRoller();
        Random random = new Random(20261216L);
        int samples = 100000;
        int c10 = 0, c20 = 0, c70 = 0;
        double sum = 0.0D;
        for (int i = 0; i < samples; i++) {
            RollResult result = roller.roll(table, null, null, random);
            double money = result.getMoney();
            sum += money;
            if (Math.abs(money - 10.0D) < 0.001D) c10++;
            else if (Math.abs(money - 20.0D) < 0.001D) c20++;
            else if (Math.abs(money - 70.0D) < 0.001D) c70++;
        }
        assertEquals(samples, c10 + c20 + c70);
        // 100k 样本下 5σ 约 0.5%，放宽到 1% 避免固定种子偶发抖动
        assertProportion("10", c10, samples, 0.10D, 0.01D);
        assertProportion("20", c20, samples, 0.20D, 0.01D);
        assertProportion("70", c70, samples, 0.70D, 0.01D);
        double expectedMean = 0.1D * 10 + 0.2D * 20 + 0.7D * 70;
        assertEquals(expectedMean, sum / samples, 0.5D);
    }

    private static void assertProportion(String label, int count, int samples, double expected, double tolerance) {
        double actual = (double) count / (double) samples;
        assertTrue(Math.abs(actual - expected) <= tolerance,
                label + " 占比 " + actual + " 偏离期望 " + expected + " 超过 " + tolerance);
    }

    @Test
    void chanceGatingAndPermissionFiltering() {
        LootTable table = singleRollTable("chance");
        table.addEntry(moneyEntry(1.0D, 25.0D, 100.0D));
        table.addEntry(moneyEntry(1.0D, 100.0D, 200.0D));
        LootRoller roller = new LootRoller();
        Random random = new Random(424242L);
        int samples = 100000;
        int c100 = 0, c200 = 0;
        for (int i = 0; i < samples; i++) {
            double money = roller.roll(table, null, null, random).getMoney();
            if (Math.abs(money - 100.0D) < 0.001D) c100++;
            else if (Math.abs(money - 200.0D) < 0.001D) c200++;
        }
        assertEquals(samples, c100 + c200);
        // A 被抽中的概率 = 25% 通过概率门控 × 1/(1+1) 权重 = 12.5%
        assertProportion("chance25", c100, samples, 0.125D, 0.01D);

        LootTable restricted = singleRollTable("restricted");
        LootEntry vip = moneyEntry(1.0D, 100.0D, 99.0D);
        vip.setPermission("xrsearch.vip");
        LootEntry normal = moneyEntry(1.0D, 100.0D, 1.0D);
        restricted.addEntry(vip);
        restricted.addEntry(normal);

        Map<String, Boolean> perms = new HashMap<String, Boolean>();
        perms.put("xrsearch.vip", Boolean.TRUE);
        Player vipPlayer = player("Vip", perms);
        Player normalPlayer = player("Normal", new HashMap<String, Boolean>());
        // 有权限的玩家在大量样本中能抽到 VIP 条目
        boolean sawVip = false;
        for (int i = 0; i < 200; i++) {
            if (roller.roll(restricted, vipPlayer, null, new Random(i)).getMoney() > 50.0D) {
                sawVip = true;
                break;
            }
        }
        assertTrue(sawVip);
        // 无权限玩家与 null 玩家永远抽不到受限条目，但普通条目仍可正常抽中
        for (int i = 0; i < 200; i++) {
            assertEquals(1.0D, roller.roll(restricted, normalPlayer, null, new Random(i)).getMoney(), 0.001D);
            assertEquals(1.0D, roller.roll(restricted, null, null, new Random(i)).getMoney(), 0.001D);
        }
    }

    @Test
    void rollCountHonorsMinAndMaxBounds() {
        LootTable table = new LootTable("rolls");
        table.setMinRolls(3);
        table.setMaxRolls(5);
        table.addEntry(moneyEntry(1.0D, 100.0D, 1.0D));
        LootRoller roller = new LootRoller();
        Random random = new Random(7L);
        boolean saw3 = false, saw4 = false, saw5 = false;
        for (int i = 0; i < 2000; i++) {
            double money = roller.roll(table, null, null, random).getMoney();
            assertTrue(money >= 3.0D && money <= 5.0D, "roll 次数越界: " + money);
            if (money == 3.0D) saw3 = true;
            if (money == 4.0D) saw4 = true;
            if (money == 5.0D) saw5 = true;
        }
        assertTrue(saw3 && saw4 && saw5, "3~5 次都应有机会出现");

        // setter 会把非法边界钳制回合法范围
        table.setMinRolls(0);
        assertEquals(1, table.getMinRolls());
        table.setMaxRolls(999);
        assertEquals(45, table.getMaxRolls());
        table.setMinRolls(99);
        assertEquals(45, table.getMinRolls());
        table.setMaxRolls(1);
        assertEquals(45, table.getMaxRolls());
    }

    @Test
    void disabledNullOrEmptyTableReturnsEmpty() {
        LootRoller roller = new LootRoller();
        Random random = new Random(1L);
        assertTrue(roller.roll(null, null, null, random).isEmpty());

        LootTable disabled = singleRollTable("disabled");
        disabled.setEnabled(false);
        disabled.addEntry(moneyEntry(1.0D, 100.0D, 50.0D));
        assertTrue(roller.roll(disabled, null, null, random).isEmpty());

        LootTable empty = singleRollTable("empty");
        assertTrue(roller.roll(empty, null, null, random).isEmpty());

        // 权重 0 / 空条目 / NaN 权重（钳制为 0）都不能被抽中
        LootTable invalid = singleRollTable("invalid");
        invalid.addEntry(new LootEntry());
        LootEntry zero = moneyEntry(0.0D, 100.0D, 10.0D);
        invalid.addEntry(zero);
        LootEntry nan = moneyEntry(1.0D, 100.0D, 20.0D);
        nan.setWeight(Double.NaN);
        invalid.addEntry(nan);
        assertTrue(roller.roll(invalid, null, null, random).isEmpty());
    }

    @Test
    void tableLevelExtrasAreAlwaysAdded() {
        LootTable table = singleRollTable("extras");
        table.setMoney(12.5D);
        table.setExp(30);
        table.addCommandValue("say hello");
        table.addCommandValue("   ");
        table.addMessage("欢迎");
        table.addMessage(null);
        table.addEntry(moneyEntry(1.0D, 100.0D, 5.0D));
        RollResult result = new LootRoller().roll(table, null, null, new Random(3L));
        assertEquals(17.5D, result.getMoney(), 0.001D);
        assertEquals(30, result.getExp());
        assertEquals(1, result.getCommands().size());
        assertEquals("say hello", result.getCommands().get(0));
        assertEquals(1, result.getMessages().size());
        assertEquals("欢迎", result.getMessages().get(0));
    }

    @Test
    void entryExtrasAndCommandsAreApplied() {
        LootTable table = new LootTable("entryextras");
        table.setMinRolls(1);
        table.setMaxRolls(1);
        Map<String, Object> map = new HashMap<String, Object>();
        map.put("weight", 1.0D);
        map.put("chance", 100.0D);
        map.put("money", 8.0D);
        map.put("exp", 15);
        map.put("command", "give %player% stone 1");
        LootEntry entry = LootEntry.deserialize(map);
        table.addEntry(entry);
        RollResult result = new LootRoller().roll(table, null, null, new Random(5L));
        assertEquals(8.0D, result.getMoney(), 0.001D);
        assertEquals(15, result.getExp());
        assertEquals(1, result.getCommands().size());
        assertEquals("give %player% stone 1", result.getCommands().get(0));
    }

    @Test
    void itemRollsRespectAmountRangeAndSplitAtMaxStack() {
        LootTable table = singleRollTable("items");
        LootEntry entry = new LootEntry(new ItemStack(Material.STONE, 1));
        entry.setWeight(1.0D);
        entry.setChance(100.0D);
        entry.setMinAmount(10);
        entry.setMaxAmount(20);
        table.addEntry(entry);
        LootRoller roller = new LootRoller();
        Random random = new Random(99L);
        for (int i = 0; i < 100; i++) {
            RollResult result = roller.roll(table, null, null, random);
            assertEquals(1, result.itemCount());
            int amount = result.getItems().get(0).getAmount();
            assertTrue(amount >= 10 && amount <= 20, "数量越界: " + amount);
            assertEquals("COMMON", result.getItemQualities().get(0));
        }

        // 最大堆叠 16 的末影珍珠，数量 64 应拆成 4 组 16
        LootTable splitTable = singleRollTable("split");
        LootEntry pearls = new LootEntry(new ItemStack(Material.ENDER_PEARL, 1));
        pearls.setWeight(1.0D);
        pearls.setChance(100.0D);
        pearls.setMinAmount(64);
        pearls.setMaxAmount(64);
        splitTable.addEntry(pearls);
        RollResult split = roller.roll(splitTable, null, null, new Random(1L));
        assertTrue(split.itemCount() >= 2, "应被最大堆叠拆分成多组");
        int total = 0;
        for (ItemStack item : split.getItems()) {
            assertEquals(Material.ENDER_PEARL, item.getType());
            total += item.getAmount();
        }
        assertEquals(64, total);
    }

    @Test
    void itemRollAppliesDisplayNameLoreAndAutoName() {
        LootTable table = singleRollTable("decorated");
        table.setAutoLoot(false);
        LootEntry entry = new LootEntry(new ItemStack(Material.DIAMOND_SWORD, 1));
        entry.setWeight(1.0D);
        entry.setChance(100.0D);
        entry.setRarity("LEGENDARY");
        entry.setDisplayName("&6王者之剑 %player%");
        entry.setLore(java.util.Arrays.asList("&7第一条", "第二条"));
        table.addEntry(entry);
        Player steve = player("Steve", null);
        List<ItemStack> items = new LootRoller().buildItems(entry, steve, table);
        assertEquals(1, items.size());
        ItemStack item = items.get(0);
        assertNotNull(item.getItemMeta());
        assertEquals("§6王者之剑 Steve", item.getItemMeta().getDisplayName());
        List<String> lore = item.getItemMeta().getLore();
        assertNotNull(lore);
        assertEquals(3, lore.size());
        assertTrue(lore.get(2).contains("稀有度"));

        // 合法名称/描述/命令按长度上限截断
        Map<String, Object> map = new HashMap<String, Object>();
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 300; i++) huge.append('x');
        map.put("id", huge.toString());
        map.put("weight", "not-a-number");
        map.put("chance", 150);
        map.put("min-amount", 0);
        map.put("max-amount", 1000);
        map.put("command", huge.toString());
        map.put("exp", Long.MAX_VALUE);
        map.put("money", Double.NaN);
        map.put("rarity", "legendary");
        map.put("permission", huge.toString());
        map.put("lore", java.util.Arrays.asList(huge.toString(), "  ", "ok"));
        map.put("auto-enchant", "false");
        LootEntry parsed = LootEntry.deserialize(map);
        assertEquals(64, parsed.getId().length());
        assertEquals(1.0D, parsed.getWeight(), 0.0001D);
        assertEquals(100.0D, parsed.getChance(), 0.0001D);
        assertEquals(1, parsed.getMinAmount());
        assertEquals(64, parsed.getMaxAmount());
        assertEquals(300, parsed.getCommand().length());
        assertEquals(RollResult.MAX_EXP, parsed.getExp());
        assertEquals(0.0D, parsed.getMoney(), 0.0001D);
        assertEquals("LEGENDARY", parsed.getRarity());
        assertEquals(128, parsed.getPermission().length());
        assertEquals(2, parsed.getLore().size());
        assertEquals(300, parsed.getLore().get(0).length());
        assertEquals("ok", parsed.getLore().get(1));
        assertTrue(LootEntry.deserialize(null) == null);
    }

    @Test
    void nestedCollectionsMergeAndRespectDepthLimit(@TempDir Path dir) throws Exception {
        File lootDir = dir.resolve("loot").toFile();
        assertTrue(lootDir.mkdirs());
        Files.write(new File(lootDir, "child.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\nentries:\n"
                        + "- money: 7\nexp: 3\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(lootDir, "parent.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\nmoney: 5\ncollections:\n- child\n"
                        + "collection-chance: 100\nentries:\n- money: 1\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(lootDir, "cyclea.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\ncollections:\n- cycleb\n"
                        + "collection-chance: 100\nentries:\n- money: 1\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(lootDir, "cycleb.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\ncollections:\n- cyclea\n"
                        + "collection-chance: 100\nentries:\n- money: 1\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(lootDir, "gated.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\ncollections:\n- vip\n- missing\n"
                        + "collection-chance: 100\nentries:\n- money: 2\n").getBytes(StandardCharsets.UTF_8));
        Files.write(new File(lootDir, "vip.yml").toPath(),
                ("enabled: true\nmin-rolls: 1\nmax-rolls: 1\npermission: xrsearch.vip\nentries:\n- money: 99\n")
                        .getBytes(StandardCharsets.UTF_8));

        LootManager manager = new LootManager(dir.toFile(), LOGGER, "test");
        manager.loadAll();
        assertNotNull(manager.getTable("parent"));
        assertNotNull(manager.getTable("cyclea"));

        LootRoller roller = manager.getRoller();
        RollResult parent = roller.roll(manager.getTable("parent"), null, manager, new Random(1L));
        // 100% 进入子奖池：child 的 7 金 + 3 经验，加上 parent 表级 5 金
        assertEquals(12.0D, parent.getMoney(), 0.001D);
        assertEquals(3, parent.getExp());

        // 自引用被深度上限截断，不能无限递归
        long start = System.nanoTime();
        RollResult self = roller.roll(manager.getTable("cyclea"), null, manager, new Random(1L));
        long elapsedMillis = (System.nanoTime() - start) / 1000000L;
        assertTrue(elapsedMillis < 1000L, "自引用递归耗时异常: " + elapsedMillis + "ms");
        assertTrue(self.isEmpty());

        // 子奖池权限不满足时回退到普通条目，不会绕过权限拿到 VIP 奖励
        RollResult gated = roller.roll(manager.getTable("gated"), null, manager, new Random(1L));
        assertEquals(2.0D, gated.getMoney(), 0.001D);
    }

    @Test
    void pickEntryHandlesNullAndSkipsInvalid() {
        LootRoller roller = new LootRoller();
        assertEquals(null, roller.pickEntry(null, null));
        LootTable table = singleRollTable("pick");
        LootEntry entry = moneyEntry(1.0D, 100.0D, 2.0D);
        table.addEntry(entry);
        assertEquals(entry, roller.pickEntry(table, null));
        assertFalse(roller.roll(table, null, null, new Random(1L)).isEmpty());
    }
}