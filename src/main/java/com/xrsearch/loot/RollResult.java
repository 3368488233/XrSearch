package com.xrsearch.loot;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.bukkit.inventory.ItemStack;
import org.bukkit.Material;

/**
 * 一次抽取的结果。
 * 包含物品、金钱、经验以及需要执行的命令。
 *
 * <p>所有累加都经过上限保护：多个子奖池、全局奖池或外部事件同时追加奖励时，
 * 不会因为 double 溢出变成 Infinity，也不会让命令列表无限膨胀。</p>
 */
public class RollResult {

    /** 搜刮界面固定为 45 个战利品格，超出部分不再生成，避免会话数组越界 */
    public static final int MAX_ITEMS = 45;

    /** 单次搜刮最多执行 256 条命令，防止递归奖池把主线程拖死 */
    public static final int MAX_COMMANDS = 256;

    /** 单次搜刮最多发送 64 条消息，避免异常配置刷屏 */
    public static final int MAX_MESSAGES = 64;

    /** 单次搜刮最多发放 100 万经验，避免异常配置直接拉爆玩家等级 */
    public static final int MAX_EXP = 1000000;

    /** 单次搜刮金额上限（1000 万亿），同时避免多个 Double.MAX_VALUE 相加溢出 */
    public static final double MAX_MONEY = 1000000000000000.0D;

    private final List<ItemStack> items = new ArrayList<ItemStack>();
    /** 与 items 一一对应的稀有度（品质），用于品质驱动刷新速度 */
    private final List<String> itemQualities = new ArrayList<String>();
    private final List<String> commands = new ArrayList<String>();
    private final List<String> messages = new ArrayList<String>();
    private double money = 0.0D;
    private int exp = 0;

    public List<ItemStack> getItems() {
        return items;
    }

    public List<String> getItemQualities() {
        return itemQualities;
    }

    /** 添加一件战利品，并记录它的品质（稀有度） */
    public void addItem(ItemStack item, String quality) {
        if (item == null || items.size() >= MAX_ITEMS) {
            return;
        }
        items.add(item);
        itemQualities.add(normalizeQuality(quality));
    }

    public List<String> getCommands() {
        return commands;
    }

    /** 追加一条发奖消息；空消息与超出上限的消息会被忽略 */
    public void addMessage(String message) {
        if (message == null || message.trim().isEmpty() || messages.size() >= MAX_MESSAGES) {
            return;
        }
        String clean = message.trim();
        messages.add(clean.length() > 4096 ? clean.substring(0, 4096) : clean);
    }

    public List<String> getMessages() {
        return messages;
    }

    /** 追加一条控制台命令；空命令与超出上限的命令会被忽略 */
    public void addCommand(String command) {
        if (command == null || command.trim().isEmpty() || commands.size() >= MAX_COMMANDS) {
            return;
        }
        String clean = command.trim();
        commands.add(clean.length() > 8192 ? clean.substring(0, 8192) : clean);
    }

    public double getMoney() {
        return money;
    }

    /**
     * 累加金钱。允许外部插件用负数扣款，但结果始终限制在 0 ~ {@link #MAX_MONEY}。
     */
    public void addMoney(double amount) {
        if (Double.isNaN(amount) || Double.isInfinite(amount)) {
            return;
        }
        double next = money + amount;
        if (Double.isNaN(next) || next <= 0.0D) {
            money = 0.0D;
        } else if (next >= MAX_MONEY) {
            money = MAX_MONEY;
        } else {
            money = next;
        }
    }

    public int getExp() {
        return exp;
    }

    /** 累加经验，忽略负数与非法值，并限制在 {@link #MAX_EXP} 以内 */
    public void addExp(int amount) {
        if (amount <= 0) {
            return;
        }
        long next = (long) exp + amount;
        exp = (int) Math.min((long) MAX_EXP, next);
    }

    /** 合并另一个结果 */
    public void merge(RollResult other) {
        if (other == null || other == this) {
            return;
        }
        for (int i = 0; i < other.items.size() && items.size() < MAX_ITEMS; i++) {
            String quality = i < other.itemQualities.size() ? other.itemQualities.get(i) : "COMMON";
            addItem(other.items.get(i), quality);
        }
        for (String command : other.commands) {
            addCommand(command);
        }
        for (String message : other.messages) {
            addMessage(message);
        }
        addMoney(other.money);
        addExp(other.exp);
        normalize();
    }

    /**
     * 校正物品数量、品质数量、命令数量与金额/经验上限。
     * 外部插件可以直接操作 {@link #getItems()} / {@link #getCommands()}，
     * 因此在事件结束后、创建会话前必须再调用一次。
     */
    public void normalize() {
        // 外部插件可以直接操作 getItems()，这里必须清掉 null / 空气 / 数量非法
        // 的物品；否则会话会把它当成“待揭示”，但玩家永远收不走，导致界面卡死。
        for (int i = items.size() - 1; i >= 0; i--) {
            ItemStack item = items.get(i);
            boolean invalid = item == null;
            if (!invalid) {
                try {
                    invalid = item.getType() == Material.AIR || item.getAmount() <= 0;
                    if (!invalid) {
                        int maxStack = 64;
                        try {
                            maxStack = Math.max(1, Math.min(64, item.getMaxStackSize()));
                        } catch (Throwable t) {
                            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/RollResult.java:156", t);
                            // 旧服务端没有 getMaxStackSize 时按 64 处理
                        }
                        if (item.getAmount() > maxStack) {
                            item.setAmount(maxStack);
                        }
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/RollResult.java:163", t);
                    invalid = true;
                }
            }
            if (invalid) {
                items.remove(i);
                if (i < itemQualities.size()) {
                    itemQualities.remove(i);
                }
            }
        }
        trimToMaxItems();
        for (int i = 0; i < itemQualities.size(); i++) {
            itemQualities.set(i, normalizeQuality(itemQualities.get(i)));
        }
        while (itemQualities.size() < items.size()) {
            itemQualities.add("COMMON");
        }
        while (itemQualities.size() > items.size()) {
            itemQualities.remove(itemQualities.size() - 1);
        }
        for (int i = commands.size() - 1; i >= 0; i--) {
            String command = commands.get(i);
            if (command == null || command.trim().isEmpty()) {
                commands.remove(i);
            } else if (command.length() > 8192) {
                commands.set(i, command.substring(0, 8192));
            }
        }
        while (commands.size() > MAX_COMMANDS) {
            commands.remove(commands.size() - 1);
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            String message = messages.get(i);
            if (message == null || message.trim().isEmpty()) {
                messages.remove(i);
            } else if (message.length() > 4096) {
                messages.set(i, message.substring(0, 4096));
            }
        }
        while (messages.size() > MAX_MESSAGES) {
            messages.remove(messages.size() - 1);
        }
        if (Double.isNaN(money) || money < 0.0D) {
            money = 0.0D;
        } else if (Double.isInfinite(money) || money > MAX_MONEY) {
            money = MAX_MONEY;
        }
        if (exp < 0) {
            exp = 0;
        } else if (exp > MAX_EXP) {
            exp = MAX_EXP;
        }
    }

    /** 只保留前 {@link #MAX_ITEMS} 件物品，并同步品质列表 */
    public void trimToMaxItems() {
        while (items.size() > MAX_ITEMS) {
            items.remove(items.size() - 1);
        }
        while (itemQualities.size() > items.size()) {
            itemQualities.remove(itemQualities.size() - 1);
        }
    }

    public boolean isEmpty() {
        // 只有消息奖励的表也应算“有奖励”：玩家打开后会看到消息并正常结束，
        // 不能因为 items/commands/money/exp 都为空就把整张表判成空表。
        return items.isEmpty() && commands.isEmpty() && messages.isEmpty()
                && money <= 0.0D && exp <= 0;
    }

    public int itemCount() {
        return items.size();
    }

    private static String normalizeQuality(String quality) {
        if (quality == null || quality.trim().isEmpty()) {
            return "COMMON";
        }
        String clean = quality.trim().toUpperCase(Locale.ROOT);
        // 外部插件可能塞入超长品质字符串，品质只用于速度映射，截断到合理长度即可。
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }
}
