package com.xrsearch.loot;

import com.xrsearch.compat.Compat;
import com.xrsearch.util.Text;
import org.bukkit.Material;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.Map;
import java.util.Random;
import com.xrsearch.hook.CraftEngineHook;
import com.xrsearch.util.ItemUtil;

/**
 * 战利品抽取引擎。
 * <p>
 * 抽取流程：
 * <ol>
 *   <li>决定本次生成几件（min-rolls ~ max-rolls）</li>
 *   <li>每件先判断是否触发子奖池（collections）</li>
 *   <li>否则在所有条目里按「概率 + 权重」抽取一条</li>
 *   <li>生成物品，处理数量、稀有度、附魔、名称、Lore</li>
 * </ol>
 */
public final class LootRoller {

    /** 单次 roll 的递归/循环预算，防止 A→B→A 的子奖池配置把主线程拖死 */
    private static final int MAX_ROLL_STEPS = 2000;
    /** 材质 -> 附魔池，避免每件装备都新建 Arrays.asList */
    private static final Map<Material, List<String>> ENCHANT_POOL_CACHE =
            new ConcurrentHashMap<Material, List<String>>();

    /**
     * 抽取一张战利品表。
     *
     * @param table  战利品表
     * @param player 玩家，可为 null（此时拒绝所有配置了条目权限的条目）
     * @param manager 战利品表管理器，用于解析子奖池
     */
    public RollResult roll(LootTable table, Player player, LootManager manager) {
        return roll(table, player, manager, ThreadLocalRandom.current());
    }

    /** 测试专用：固定随机种子验证概率分布；线上入口仍使用 ThreadLocalRandom。 */
    RollResult roll(LootTable table, Player player, LootManager manager, Random random) {
        return roll(table, player, manager, 0, new int[]{MAX_ROLL_STEPS}, random);
    }

    private RollResult roll(LootTable table, Player player, LootManager manager, int depth, int[] budget, Random random) {
        RollResult result = new RollResult();
        if (table == null || !table.isEnabled() || depth > 5 || budget[0] <= 0) {
            return result;
        }

        int count = Math.min(RollResult.MAX_ITEMS, randomInt(table.getMinRolls(), table.getMaxRolls(), random));
        for (int i = 0; i < count; i++) {
            // 递归子奖池共享同一份预算：无论配置多少层嵌套，单次抽取最多执行 2000 步。
            if (budget[0]-- <= 0 || result.itemCount() >= RollResult.MAX_ITEMS) {
                break;
            }
            // 先判断是否走子奖池
            List<String> collections = table.getCollections();
            if (!collections.isEmpty()
                    && random.nextDouble() * 100.0D < table.getCollectionChance()) {
                String collectionName = null;
                try {
                    collectionName = collections.get(random.nextInt(collections.size()));
                } catch (IndexOutOfBoundsException ignored) {
                    // 编辑器恰好删除了最后一个子奖池；跳过本次子奖池分支即可。
                }
                LootTable collection = collectionName == null || manager == null
                        ? null : manager.getTable(collectionName);
                // 子奖池也必须重新校验自己的权限/条件：否则把 VIP 表挂到普通表下，
                // 普通玩家就能绕过顶层检查拿到受限内容。
                if (collection != null && collection.isEnabled() && collection.isAvailableTo(player)) {
                    result.merge(roll(collection, player, manager, depth + 1, budget, random));
                    continue;
                }
            }
            LootEntry entry = pickEntry(table, player, random);
            if (entry == null) {
                continue;
            }
            // 只构建还能放下的物品，避免 64 个不可堆叠物品白白克隆、加 Lore 后被丢弃。
            int room = RollResult.MAX_ITEMS - result.itemCount();
            for (ItemStack built : buildItems(entry, player, table, room, random)) {
                result.addItem(built, entry.resolveRarity(built));
            }
            if (entry.getMoney() > 0) {
                result.addMoney(entry.getMoney());
            }
            if (entry.getExp() > 0) {
                result.addExp(entry.getExp());
            }
            if (entry.getCommand() != null && !entry.getCommand().isEmpty()) {
                result.addCommand(entry.getCommand());
            }
        }

        if (table.getMoney() > 0) {
            result.addMoney(table.getMoney());
        }
        if (table.getExp() > 0) {
            result.addExp(table.getExp());
        }
        for (String command : table.getCommands()) {
            if (command != null && !command.trim().isEmpty()) {
                result.addCommand(command);
            }
        }
        for (String message : table.getMessages()) {
            if (message != null && !message.trim().isEmpty()) {
                result.addMessage(message);
            }
        }
        return result;
    }

    /**
     * 按权重抽一条。先过滤权限与概率，再用“加权蓄水池”一次遍历完成，
     * 不再为每次抽取创建候选 List（512 条目 × 45 次抽取时会放大成两万多份临时对象）。
     */
    public LootEntry pickEntry(LootTable table, Player player) {
        return pickEntry(table, player, ThreadLocalRandom.current());
    }

    /** 测试专用：使用指定随机源按权重抽样。 */
    LootEntry pickEntry(LootTable table, Player player, Random random) {
        if (table == null) {
            return null;
        }
        LootEntry selected = null;
        double total = 0.0D;
        for (LootEntry entry : table.getEntries()) {
            if (entry == null || entry.isEmpty()) {
                continue;
            }
            // 权重在编辑器/网页保存时可能被并发修改，单次抽样使用同一个快照值，
            // 避免 total 与替换概率读到两个不同数字。
            double weight = entry.getWeight();
            if (weight <= 0.0D || Double.isNaN(weight)) {
                continue;
            }
            // 条目权限也必须失败关闭：没有玩家上下文时不能把受限条目当成无限制物品发放。
            if (entry.getPermission() != null && !entry.getPermission().isEmpty()
                    && (player == null || !player.hasPermission(entry.getPermission()))) {
                continue;
            }
            if (entry.getChance() < 100.0D
                    && random.nextDouble() * 100.0D >= entry.getChance()) {
                continue;
            }
            total += weight;
            // 加权蓄水池：每个候选以 weight/total 的概率替换当前结果，
            // 最终分布与“先收集再按总权重随机”完全一致，但只用常量内存。
            if (random.nextDouble() < weight / total) {
                selected = entry;
            }
        }
        return total > 0.0D ? selected : null;
    }

    /**
     * 根据一条战利品生成实际物品。
     * 数量超过堆叠上限时会自动拆成多份。
     */
    public List<ItemStack> buildItems(LootEntry entry, Player player, LootTable table) {
        return buildItems(entry, player, table, RollResult.MAX_ITEMS, ThreadLocalRandom.current());
    }

    /**
     * 根据一条战利品生成实际物品，最多生成 limit 件。
     * 数量超过堆叠上限时会自动拆成多份。
     */
    private List<ItemStack> buildItems(LootEntry entry, Player player, LootTable table, int limit, Random random) {
        List<ItemStack> result = new ArrayList<ItemStack>();
        if (entry == null || limit <= 0) {
            return result;
        }
        ItemStack base = null;
        if (entry.getCraftEngineItem() != null && !entry.getCraftEngineItem().isEmpty()) {
            // CraftEngine 自定义物品带完整 NBT，不能靠 material 重建；
            // 每次抽取时调用 CE API 构建，保证物品行为、模型、客户端数据完整。
            // ce-item 优先于普通 item，避免旧配置同时存在两段时发出错误的原版物品。
            base = CraftEngineHook.createItem(entry.getCraftEngineItem(), 1, player);
        }
        if (base == null) {
            // CE 未安装/物品 ID 失效时退回普通 item，避免整条战利品静默消失。
            base = entry.getItem();
        }
        if (base == null) {
            return result;
        }
        int amount = randomInt(entry.getMinAmount(), entry.getMaxAmount(), random);
        int maxStack = 64;
        try {
            // CE 自定义物品可能有自己的堆叠上限，优先使用 ItemStack 的值；
            // 旧服务端没有该方法时再退回材质默认值。
            maxStack = Math.max(1, base.getMaxStackSize());
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootRoller.java:208", t);
            try {
                maxStack = Math.max(1, base.getType().getMaxStackSize());
            } catch (Throwable t2) {
                maxStack = 64;
            }
        }
        int remaining = amount;
        while (remaining > 0 && result.size() < limit) {
            int stackSize = Math.min(maxStack, remaining);
            ItemStack item;
            try {
                item = base.clone();
            } catch (Throwable cloneFailure) {
                // CE/第三方 NBT 物品可能不允许直接 clone；退回安全复制，仍保留物品。
                item = ItemUtil.copy(base);
            }
            if (item == null) {
                // 复制失败时不能先扣 remaining：否则这一份战利品会被静默吞掉。
                // 保留剩余数量并结束本条目的生成，交给上层日志与其它条目继续发放。
                org.bukkit.Bukkit.getLogger().warning("战利品复制失败，已跳过本条剩余数量: "
                        + entry.getId() + " x" + remaining);
                break;
            }
            try {
                item.setAmount(stackSize);
            } catch (Throwable amountFailure) {
                try {
                    item.setAmount(Math.min(64, stackSize));
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootRoller.java:237", t);
                    org.bukkit.Bukkit.getLogger().warning("战利品数量写入失败，已跳过本条: "
                            + entry.getId() + " x" + stackSize);
                    break;
                }
            }
            try {
                decorate(item, entry, player, table);
            } catch (Throwable decorationFailure) {
                // 名称/Lore/附魔/品质计算失败时保留基础物品，不能因为表现层异常
                // 让整次搜刮失败或让玩家永久卡在开箱流程。
                org.bukkit.Bukkit.getLogger().warning("装饰战利品失败，已发放基础物品: "
                        + entry.getId() + " - " + decorationFailure.getMessage());
            }
            result.add(item);
            remaining -= stackSize;
        }
        return result;
    }

    /** 给物品加上名称、Lore、附魔、稀有度 */
    private void decorate(ItemStack item, LootEntry entry, Player player, LootTable table) {
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return;
        }
        // 自动附魔必须先执行，品质评分要读取附魔结果
        if (entry.isAutoEnchant()) {
            autoEnchant(item, meta, entry);
            // 先写回附魔，后面的品质评分才能读到真实附魔等级
            item.setItemMeta(meta);
            meta = item.getItemMeta();
            if (meta == null) {
                return;
            }
        }

        String rarity = entry.resolveRarity(item);
        String rarityColor = LootEntry.Rarity.color(rarity);
        String rarityName = LootEntry.Rarity.display(rarity);

        // 名称处理
        String name = null;
        if (entry.getDisplayName() != null && !entry.getDisplayName().isEmpty()) {
            name = entry.getDisplayName();
        } else if (table != null && table.isAutoName()) {
            name = rarityColor + "[" + rarityName + "] " + Text.materialName(item.getType().name());
        } else if (meta.hasDisplayName()) {
            name = meta.getDisplayName();
        } else if (!"COMMON".equals(rarity)) {
            name = rarityColor + Text.readable(item.getType().name());
        }
        if (name != null) {
            meta.setDisplayName(Text.color(replace(name, player)));
        }

        // Lore 处理
        List<String> lore = new ArrayList<String>();
        if (meta.hasLore()) {
            lore.addAll(meta.getLore());
        }
        if (entry.getLore() != null) {
            for (String line : entry.getLore()) {
                if (line != null) {
                    lore.add(Text.color(replace(line, player)));
                }
            }
        }
        if (!"COMMON".equals(rarity)) {
            lore.add(Text.color("&8稀有度: " + rarityColor + rarityName));
        }
        if (!lore.isEmpty()) {
            meta.setLore(lore);
        }

        item.setItemMeta(meta);
    }

    /** 给装备随机附魔 */
    private void autoEnchant(ItemStack item, ItemMeta meta, LootEntry entry) {
        List<String> pool = enchantPool(item.getType());
        if (pool.isEmpty()) {
            return;
        }
        int count = 1 + ThreadLocalRandom.current().nextInt(3);
        List<String> used = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            String name = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
            if (used.contains(name)) {
                continue;
            }
            used.add(name);
            Enchantment enchantment = Compat.getEnchantment(name);
            if (enchantment == null) {
                continue;
            }
            int max = 3;
            try {
                max = Math.max(1, Math.min(3, enchantment.getMaxLevel()));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootRoller.java:336", t);
                max = 3;
            }
            int level = 1 + ThreadLocalRandom.current().nextInt(max);
            try {
                meta.addEnchant(enchantment, level, true);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootRoller.java:342", t);
                // 忽略
            }
        }
    }

    /** 根据物品类型返回可用的附魔池 */
    private List<String> enchantPool(Material material) {
        List<String> cached = ENCHANT_POOL_CACHE.get(material);
        if (cached != null) {
            return cached;
        }
        List<String> pool = buildEnchantPool(material);
        ENCHANT_POOL_CACHE.put(material, pool);
        return pool;
    }

    private List<String> buildEnchantPool(Material material) {
        String name = material.name().toUpperCase(Locale.ROOT);
        if (name.endsWith("_SWORD")) {
            return Arrays.asList("SHARPNESS", "SMITE", "BANE_OF_ARTHROPODS", "KNOCKBACK",
                    "FIRE_ASPECT", "LOOTING", "UNBREAKING", "MENDING", "SWEEPING_EDGE");
        }
        if (name.endsWith("_AXE")) {
            return Arrays.asList("SHARPNESS", "EFFICIENCY", "UNBREAKING", "MENDING");
        }
        if (name.endsWith("_PICKAXE")) {
            return Arrays.asList("EFFICIENCY", "FORTUNE", "SILK_TOUCH", "UNBREAKING", "MENDING");
        }
        if (name.endsWith("_SHOVEL") || name.endsWith("_SPADE")) {
            return Arrays.asList("EFFICIENCY", "FORTUNE", "SILK_TOUCH", "UNBREAKING", "MENDING");
        }
        if (name.endsWith("_HELMET")) {
            return Arrays.asList("PROTECTION", "RESPIRATION", "AQUA_AFFINITY", "UNBREAKING", "MENDING");
        }
        if (name.endsWith("_CHESTPLATE") || name.endsWith("_LEGGINGS")) {
            return Arrays.asList("PROTECTION", "FIRE_PROTECTION", "BLAST_PROTECTION",
                    "PROJECTILE_PROTECTION", "UNBREAKING", "MENDING");
        }
        if (name.endsWith("_BOOTS")) {
            return Arrays.asList("PROTECTION", "FEATHER_FALLING", "DEPTH_STRIDER",
                    "UNBREAKING", "MENDING");
        }
        if (name.equals("BOW")) {
            return Arrays.asList("POWER", "PUNCH", "FLAME", "INFINITY", "UNBREAKING");
        }
        if (name.equals("FISHING_ROD")) {
            return Arrays.asList("LUCK_OF_THE_SEA", "LURE", "UNBREAKING", "MENDING");
        }
        if (name.equals("ELYTRA")) {
            return Arrays.asList("UNBREAKING", "MENDING");
        }
        return Arrays.asList("UNBREAKING", "MENDING");
    }

    /** 替换物品名称/Lore 中的占位符 */
    private String replace(String text, Player player) {
        if (text == null) {
            return "";
        }
        String result = text;
        if (player != null) {
            result = result.replace("%player%", player.getName());
        }
        return result;
    }

    /** 闭区间随机整数 */
    private int randomInt(int min, int max, Random random) {
        if (max <= min) {
            return min;
        }
        return min + random.nextInt(max - min + 1);
    }
}
