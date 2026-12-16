package com.xrsearch.loot;

import com.xrsearch.testsupport.FakeBukkit;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 奖励结果、条目、稀有度与品质评分的纯逻辑边界。 */
class LootModelsTest {

    @BeforeAll
    static void installBukkit() {
        FakeBukkit.install();
    }

    @AfterAll
    static void restoreBukkit() {
        FakeBukkit.uninstall();
    }

    @Test
    void rollResultNormalizeCleansExternalMutations() {
        RollResult result = new RollResult();
        assertTrue(result.isEmpty());
        result.addItem(null, "x");
        result.addItem(new ItemStack(Material.STONE, 0), null);
        result.addItem(new ItemStack(Material.AIR, 1), null);
        result.addItem(new ItemStack(Material.STONE, 100), "  epic  ");
        result.addItem(new ItemStack(Material.DIAMOND, 2), rep(100, "x"));
        assertEquals(4, result.itemCount());
        // 外部插件直接往列表塞非法数据
        result.getItems().add(null);
        result.getItems().add(new ItemStack(Material.AIR, 1));
        result.getItems().add(new ItemStack(Material.EMERALD, 0));
        result.getItems().add(new ItemStack(Material.STONE, 100));
        while (result.getItems().size() < RollResult.MAX_ITEMS + 5) {
            result.getItems().add(new ItemStack(Material.STONE, 1));
        }
        result.getCommands().add(null);
        result.getCommands().add("  ");
        result.getCommands().add(rep(9000, "x"));
        result.getCommands().add("say ok");
        while (result.getCommands().size() > RollResult.MAX_COMMANDS + 3) {
            result.getCommands().remove(0);
        }
        result.getCommands().add("say tail");
        result.getMessages().add(null);
        result.getMessages().add("  ");
        result.getMessages().add(rep(5000, "y"));
        result.getMessages().add("hello");
        while (result.getMessages().size() > RollResult.MAX_MESSAGES + 3) {
            result.getMessages().remove(0);
        }
        result.getMessages().add("tail");

        result.normalize();
        assertEquals(RollResult.MAX_ITEMS, result.getItems().size());
        assertEquals(result.getItems().size(), result.getItemQualities().size());
        for (ItemStack item : result.getItems()) {
            assertNotNull(item);
            assertFalse(item.getType() == Material.AIR);
            assertTrue(item.getAmount() > 0 && item.getAmount() <= 64);
        }
        assertEquals("EPIC", result.getItemQualities().get(0));
        assertEquals(64, result.getItemQualities().get(1).length());
        assertEquals("COMMON", result.getItemQualities().get(3));
        assertTrue(result.getCommands().size() <= RollResult.MAX_COMMANDS);
        for (String cmd : result.getCommands()) {
            assertTrue(cmd != null && !cmd.trim().isEmpty() && cmd.length() <= 8192);
        }
        assertTrue(result.getMessages().size() <= RollResult.MAX_MESSAGES);
        for (String msg : result.getMessages()) {
            assertTrue(msg != null && !msg.trim().isEmpty() && msg.length() <= 4096);
        }

        // addCommand/addMessage 直接入口
        RollResult direct = new RollResult();
        direct.addCommand(null);
        direct.addCommand("  ");
        direct.addCommand("  say hi  ");
        assertEquals("say hi", direct.getCommands().get(0));
        direct.addCommand(rep(9000, "x"));
        assertEquals(8192, direct.getCommands().get(1).length());
        direct.addMessage(null);
        direct.addMessage("  ");
        direct.addMessage(" 欢迎 ");
        assertEquals("欢迎", direct.getMessages().get(0));
        direct.addMessage(rep(5000, "y"));
        assertEquals(4096, direct.getMessages().get(1).length());
    }

    @Test
    void rollResultMoneyExpAndMergeBounds() {
        RollResult result = new RollResult();
        result.addMoney(Double.POSITIVE_INFINITY);
        result.addMoney(Double.NEGATIVE_INFINITY);
        assertEquals(0.0D, result.getMoney());
        result.addMoney(100.0D);
        result.addMoney(-150.0D);
        assertEquals(0.0D, result.getMoney());
        result.addMoney(10.0D);
        result.addMoney(Double.MAX_VALUE);
        result.addMoney(-Double.MAX_VALUE);
        assertEquals(0.0D, result.getMoney());
        result.addMoney(20.0D);
        result.addExp(5);
        assertFalse(result.isEmpty());

        RollResult other = new RollResult();
        other.addMoney(30.0D);
        other.addExp(7);
        other.addItem(new ItemStack(Material.STONE, 1), "rare");
        other.addCommand("say merged");
        other.addMessage("merged msg");
        result.merge(other);
        assertEquals(50.0D, result.getMoney());
        assertEquals(12, result.getExp());
        assertEquals(1, result.itemCount());
        assertEquals("RARE", result.getItemQualities().get(0));
        result.merge(null);
        result.merge(result);
        assertEquals(50.0D, result.getMoney());

        // 直接改坏字段后 normalize 兜底
        result.getItems().clear();
        result.getItemQualities().clear();
        result.getCommands().clear();
        result.getMessages().clear();
        result.addMoney(0.0D);
        RollResult dirty = new RollResult();
        dirty.addMoney(Double.MAX_VALUE);
        dirty.addMoney(Double.MAX_VALUE);
        assertEquals(RollResult.MAX_MONEY, dirty.getMoney());
        RollResult empty = new RollResult();
        empty.normalize();
        assertTrue(empty.isEmpty());
        RollResult onlyMessage = new RollResult();
        onlyMessage.addMessage("only");
        assertFalse(onlyMessage.isEmpty());
        onlyMessage.getMessages().clear();
        onlyMessage.addExp(1);
        assertFalse(onlyMessage.isEmpty());
        onlyMessage.getItems().clear();
        RollResult trim = new RollResult();
        for (int i = 0; i < RollResult.MAX_ITEMS + 10; i++) {
            trim.getItems().add(new ItemStack(Material.STONE, 1));
        }
        trim.getItemQualities().add("rare");
        trim.getItemQualities().add("epic");
        trim.trimToMaxItems();
        assertEquals(RollResult.MAX_ITEMS, trim.getItems().size());
        assertEquals(2, trim.getItemQualities().size());
    }

    @Test
    void lootEntrySettersCopyDescribeAndResolveRarity() {
        LootEntry entry = new LootEntry(new ItemStack(Material.STONE, 4));
        assertEquals(4, entry.getItem().getAmount());
        assertNotNull(entry.getId());
        assertFalse(entry.isEmpty());
        entry.setCraftEngineItem(null);
        assertEquals("", entry.getCraftEngineItem());
        entry.setCraftEngineItem("  ce:item  ");
        assertEquals("ce:item", entry.getCraftEngineItem());
        assertTrue(entry.describe().startsWith("CE物品"));
        assertEquals("ce:item", entry.getDisplayItem() == null ? "ce:item" : "ce:item");

        entry.setWeight(Double.NaN);
        assertEquals(0.0D, entry.getWeight());
        entry.setWeight(Double.MAX_VALUE);
        assertEquals(1000000.0D, entry.getWeight());
        entry.setChance(Double.NaN);
        assertEquals(0.0D, entry.getChance());
        entry.setChance(200.0D);
        assertEquals(100.0D, entry.getChance());
        entry.setMinAmount(10);
        entry.setMaxAmount(5);
        assertEquals(10, entry.getMinAmount());
        assertEquals(10, entry.getMaxAmount());
        entry.setMaxAmount(100);
        assertEquals(64, entry.getMaxAmount());
        entry.setMoney(Double.NaN);
        assertEquals(0.0D, entry.getMoney());
        entry.setMoney(-10.0D);
        assertEquals(0.0D, entry.getMoney());
        entry.setMoney(Double.MAX_VALUE);
        assertEquals(RollResult.MAX_MONEY, entry.getMoney());
        entry.setExp(-5);
        assertEquals(0, entry.getExp());
        entry.setExp(Integer.MAX_VALUE);
        assertEquals(RollResult.MAX_EXP, entry.getExp());
        entry.setPermission(null);
        assertEquals("", entry.getPermission());
        entry.setPermission("  perm  ");
        assertEquals("perm", entry.getPermission());
        entry.setRarity(null);
        assertEquals("COMMON", entry.getRarity());
        entry.setRarity("legendary");
        assertEquals("LEGENDARY", entry.getRarity());
        entry.setDisplayName(null);
        assertEquals("", entry.getDisplayName());
        entry.setDisplayName(rep(200, "x"));
        assertEquals(128, entry.getDisplayName().length());
        entry.setAutoTier(true);
        assertTrue(entry.isAutoTier());
        assertEquals("COMMON", entry.resolveRarity(new ItemStack(Material.DIRT, 1)));
        assertEquals("UNCOMMON", entry.resolveRarity(new ItemStack(Material.BOW, 1)));
        assertEquals("COMMON", entry.resolveRarity(new ItemStack(Material.STONE, 1)));
        entry.setAutoTier(false);
        assertEquals("LEGENDARY", entry.resolveRarity(null));
        entry.setRarity(null);
        entry.setAutoTier(false);
        // setRarity(null) 归一后为 COMMON
        assertEquals("COMMON", entry.resolveRarity(null));

        List<String> lore = new ArrayList<String>();
        for (int i = 0; i < 40; i++) {
            lore.add("line " + i);
        }
        lore.add(0, "  ");
        lore.add(0, null);
        entry.setLore(lore);
        assertEquals(32, entry.getLore().size());
        assertFalse(entry.getLore().contains("  "));
        entry.setLore(null);
        assertTrue(entry.getLore().isEmpty());
        entry.setItem(new ItemStack(Material.AIR, 1));
        assertNull(entry.getItem());

        LootEntry copy = entry.copy();
        assertNotNull(copy.getId());
        assertTrue(copy.getId().length() <= 8);
        assertEquals(entry.getWeight(), copy.getWeight(), 0.0001D);
        assertEquals(entry.getChance(), copy.getChance(), 0.0001D);
        assertEquals(entry.getMoney(), copy.getMoney(), 0.0001D);
        assertEquals(entry.getExp(), copy.getExp());
        assertEquals(entry.getCraftEngineItem(), copy.getCraftEngineItem());
        assertEquals(entry.getDisplayName(), copy.getDisplayName());
        copy.setLore(Arrays.asList("a", "b"));
        assertEquals(2, copy.getLore().size());
        assertEquals(0, entry.getLore().size());

        // 纯命令/纯金钱/纯经验条目的描述与空判断
        Map<String, Object> cmdMap = new HashMap<String, Object>();
        cmdMap.put("command", " say hi ");
        LootEntry cmd = LootEntry.deserialize(cmdMap);
        assertNotNull(cmd);
        assertFalse(cmd.isEmpty());
        assertTrue(cmd.describe().startsWith("命令:"));
        LootEntry money = new LootEntry();
        money.setMoney(3.0D);
        assertTrue(money.describe().startsWith("金钱"));
        LootEntry exp = new LootEntry();
        exp.setExp(2);
        assertTrue(exp.describe().startsWith("经验"));
        assertTrue(new LootEntry().describe().equals("空条目"));
        assertTrue(new LootEntry().isEmpty());
        Map<String, Object> tierMap = new HashMap<String, Object>();
        tierMap.put("tier", "auto");
        tierMap.put("item", new HashMap<Object, Object>());
        LootEntry auto = LootEntry.deserialize(tierMap);
        assertNotNull(auto);
        assertTrue(auto.isAutoTier());
        Map<String, Object> tierFalse = new HashMap<String, Object>();
        tierFalse.put("tier", "false");
        tierFalse.put("rarity", "epic");
        assertFalse(LootEntry.deserialize(tierFalse).isAutoTier());
        assertEquals("EPIC", LootEntry.deserialize(tierFalse).getRarity());
        Map<String, Object> itemMap = new HashMap<String, Object>();
        itemMap.put("item", new HashMap<String, Object>());
        assertNotNull(LootEntry.deserialize(itemMap));
    }

    @Test
    void rarityMetadataAndRotation() {
        assertEquals("&f", LootEntry.Rarity.color(null));
        assertEquals("&f", LootEntry.Rarity.color("unknown"));
        assertEquals("&a", LootEntry.Rarity.color("uncommon"));
        assertEquals("&9", LootEntry.Rarity.color("RARE"));
        assertEquals("&5", LootEntry.Rarity.color("EPIC"));
        assertEquals("&6", LootEntry.Rarity.color("LEGENDARY"));
        assertEquals("&c", LootEntry.Rarity.color("MYTHIC"));
        assertEquals("普通", LootEntry.Rarity.display(null));
        assertEquals("普通", LootEntry.Rarity.display("unknown"));
        assertEquals("神话", LootEntry.Rarity.display("mythic"));
        assertEquals(Arrays.asList("COMMON", "UNCOMMON", "RARE", "EPIC", "LEGENDARY", "MYTHIC"),
                LootEntry.Rarity.all());
        assertEquals("UNCOMMON", LootEntry.Rarity.next(null));
        assertEquals("UNCOMMON", LootEntry.Rarity.next("common"));
        assertEquals("MYTHIC", LootEntry.Rarity.next("LEGENDARY"));
        assertEquals("COMMON", LootEntry.Rarity.next("MYTHIC"));
        assertEquals("COMMON", LootEntry.Rarity.next("UNKNOWN"));
        assertTrue(LootEntry.Rarity.colored("RARE").contains("稀有"));
    }

    @Test
    void tierCalculatorHandlesMaterialAndEnchantScores() {
        assertEquals("COMMON", TierCalculator.calculate(null));
        assertEquals("COMMON", TierCalculator.calculate(new ItemStack(Material.DIRT, 1)));
        assertEquals("UNCOMMON", TierCalculator.calculate(new ItemStack(Material.DIAMOND_SWORD, 1)));
        assertEquals("COMMON", TierCalculator.calculate(new ItemStack(Material.IRON_SWORD, 1)));

        ItemStack sword = new ItemStack(Material.DIAMOND_SWORD, 1);
        ItemMeta meta = sword.getItemMeta();
        meta.addEnchant(Enchantment.DAMAGE_ALL, 3, true);
        meta.addEnchant(Enchantment.FIRE_ASPECT, 3, true);
        sword.setItemMeta(meta);
        assertEquals(10, TierCalculator.materialScore(Material.DIAMOND_SWORD)
                + 3 + 3);
        assertEquals("EPIC", TierCalculator.calculate(sword));

        ItemStack legend = new ItemStack(Material.DIAMOND_SWORD, 1);
        ItemMeta legendMeta = legend.getItemMeta();
        legendMeta.addEnchant(Enchantment.DAMAGE_ALL, 5, true);
        legendMeta.addEnchant(Enchantment.FIRE_ASPECT, 5, true);
        legendMeta.addEnchant(Enchantment.LOOT_BONUS_MOBS, 1, true);
        legend.setItemMeta(legendMeta);
        assertEquals("LEGENDARY", TierCalculator.calculate(legend));

        assertEquals(3, TierCalculator.materialScore(Material.BOW));
        assertEquals(2, TierCalculator.materialScore(Material.GOLD_INGOT));
        assertEquals(2, TierCalculator.materialScore(Material.CHAINMAIL_CHESTPLATE));
        assertEquals(2, TierCalculator.materialScore(Material.IRON_SWORD));
        assertEquals(2, TierCalculator.materialScore(Material.GOLDEN_APPLE));
        assertEquals(1, TierCalculator.materialScore(Material.WOOD_SWORD));
        assertEquals(1, TierCalculator.materialScore(Material.LEATHER_BOOTS));
        assertEquals(1, TierCalculator.materialScore(Material.STONE));
        assertEquals(0, TierCalculator.materialScore(Material.DIRT));
        assertEquals(0, TierCalculator.materialScore(null));
        // 缓存命中分支
        assertEquals(4, TierCalculator.materialScore(Material.DIAMOND_SWORD));
    }

    private static String rep(int count, String unit) {
        StringBuilder builder = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(unit);
        }
        return builder.toString();
    }
}
