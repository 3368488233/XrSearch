package com.xrsearch.loot;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 奖励与条目边界，防止异常配置把数量/金额/命令列表无限放大。 */
class LootBoundsTest {

    @Test
    void rollResultClampsMoneyAndExp() {
        RollResult result = new RollResult();
        result.addMoney(Double.NaN);
        assertEquals(0.0D, result.getMoney(), 0.0001D);
        result.addMoney(500.0D);
        result.addMoney(Double.MAX_VALUE);
        assertEquals(RollResult.MAX_MONEY, result.getMoney(), 0.0001D);
        result.addMoney(-Double.MAX_VALUE);
        assertEquals(0.0D, result.getMoney(), 0.0001D);

        result.addExp(-1);
        assertEquals(0, result.getExp());
        result.addExp(Integer.MAX_VALUE);
        result.addExp(Integer.MAX_VALUE);
        assertEquals(RollResult.MAX_EXP, result.getExp());
    }

    @Test
    void commandAndMessageListsAreBounded() {
        RollResult result = new RollResult();
        for (int i = 0; i < RollResult.MAX_COMMANDS + 10; i++) {
            result.addCommand("say " + i);
        }
        assertEquals(RollResult.MAX_COMMANDS, result.getCommands().size());
        assertTrue(result.getCommands().get(0).startsWith("say "));

        for (int i = 0; i < RollResult.MAX_MESSAGES + 10; i++) {
            result.addMessage("消息 " + i);
        }
        assertEquals(RollResult.MAX_MESSAGES, result.getMessages().size());
    }

    @Test
    void lootEntryClampsWeightChanceAndAmounts() {
        LootEntry entry = new LootEntry();
        entry.setWeight(-1.0D);
        assertEquals(0.0D, entry.getWeight(), 0.0001D);
        entry.setChance(101.0D);
        assertEquals(100.0D, entry.getChance(), 0.0001D);
        entry.setMinAmount(0);
        assertEquals(1, entry.getMinAmount());
        entry.setMaxAmount(999);
        assertEquals(64, entry.getMaxAmount());
        entry.setMinAmount(64);
        assertEquals(64, entry.getMinAmount());
        assertEquals(64, entry.getMaxAmount());
    }
}