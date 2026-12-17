package com.xrsearch.search;

import com.xrsearch.XrSearch;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.Messages;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.loot.LootGranter;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.ProgressColor;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 一次搜刮会话。
 * <p>
 * 玩家右键搜刮点后创建，负责：
 * <ul>
 *   <li>打开搜刮界面（默认 27 格，超过 27 件时使用 45 格）</li>
 *   <li>按配置的速度逐格揭示战利品（三角洲式翻找）</li>
 *   <li>处理点击拾取、自动入包、关闭界面与移动打断</li>
 *   <li>结算金币、经验、命令、冷却、方块销毁</li>
 * </ul>
 * 同一时间每位玩家只能有一个会话。
 */
abstract class SearchSessionRenderer extends SessionState {

    /**
     * 未搜索格子的图标。
     * <p>
     * percent 只应传给“当前正在搜索的那一格”：该格使用染色玻璃块/玻璃板 + 堆叠数量显示百分比；
     * 其他未揭示格使用 percent=0 的静态占位，不显示数字。材质不可用时自动回退到
     * 原来的静态占位，不影响搜刮逻辑。
     * <p>
     * 契约：该方法不返回 null。构造失败会抛异常，由调用方按“本次刷新失败”处理，
     * 下一 tick 继续重试，不会把空格子写进界面。
     */
    protected ItemStack buildUnknownItem(int percent) {
        if (percent > 0 && slotProgressEnabled) {
            ItemStack progressItem = slotProgress == null
                    ? null : slotProgress.createForDisplay(player, settings, percent);
            if (progressItem != null) {
                return progressItem;
            }
        }
        List<String> lore = new ArrayList<String>();
        if (percent > 0) {
            lore.add("&7搜索进度 &f" + percent + "%");
        }
        lore.add("&7正在搜索战利品...");
        String configuredMaterial = settings.searchingMaterial;
        String resolvedMaterial = ProgressColor.isKnown(configuredMaterial)
                ? ProgressColor.glassMaterial(configuredMaterial, settings.placeholderShape)
                : configuredMaterial;
        Material material = MaterialCompat.firstOf(resolvedMaterial,
                "LIGHT_GRAY_STAINED_GLASS_PANE", "WHITE_STAINED_GLASS_PANE", "WHITE_STAINED_GLASS",
                "GRAY_STAINED_GLASS", "STAINED_GLASS_PANE", "PAPER");
        String name = settings.searchingName == null ? "&f搜索中" : settings.searchingName;
        if (name.contains("%progress%")) {
            name = name.replace("%progress%", percent > 0 ? percent + "%" : "").trim();
        } else if (percent > 0) {
            name = name + " &7" + percent + "%";
        }
        ItemStack item = ItemUtil.guiItem(material, name, lore);
        ItemUtil.applyLegacyData(item, resolvedMaterial);
        // 正常路径由 SlotProgress 构造带数量的进度物品；只有玻璃/ItemMeta
        // 不可用时才会走到这里。兜底占位也必须把百分比写进堆叠数量，否则
        // 旧服务端或第三方物品实现会让“格内进度数字”彻底消失。
        if (percent > 0) {
            int amount = Math.max(1, Math.min(99, percent));
            try {
                item.setAmount(amount);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionRenderer.java:94", t);
                try {
                    item.setAmount(Math.min(amount, 64));
                } catch (Throwable tAgain) {
                    // 连数量都不支持时保留名称/Lore 中的百分比，至少不丢功能。
                }
            }
        }
        if (settings.searchingModelData > 0) {
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                Compat.setCustomModelData(meta, settings.searchingModelData);
                item.setItemMeta(meta);
            }
        }
        return item;
    }

    /**
     * 当前正在搜索的那一件战利品的独立百分比。
     * <p>
     * 与全局 BossBar 不同：这里按“当前这一件的搜索时长”从 1% 走到 99%，
     * 100% 时下一 tick 用战利品替换该格。其他未揭示格不显示数字。
     */
    protected int currentItemProgressPercent() {
        // 调用方 refreshSlotProgress() 已经先判断 slotProgressEnabled；
        // 这里不再重复读字段，保持热路径只做一次开关判断。
        return SessionProgress.currentItemProgressPercent(totalItems, revealed, revealDelayCount,
                currentItemDurationMillis, elapsedMillis, currentItemStartMillis);
    }

    /**
     * 底部整体进度：按整场真实耗时计算，而不是只按已揭晓件数跳变。
     * 未完成时最高显示 99%；完成由 finishSearch() 的 closeDisplaySafely(true) 刷到 100%。
     */
    protected int overallProgressPercent() {
        return SessionProgress.overallProgressPercent(totalItems, revealed,
                totalDurationMillis, elapsedMillis);
    }

    /**
     * 只在当前正在搜索的格位上显示进度；其他未揭示格保持静态占位。
     * 旧格位在换目标时恢复静态外观（已经揭示的格位由战利品覆盖，不需要恢复）。
     */
    protected boolean updateSlotProgress(int activeSlot, int percent) {
        if (inventory == null || finished || percent <= 0
                || activeSlot < 0 || activeSlot >= lootSlotCount || revealedFlags[activeSlot]) {
            return false;
        }
        ItemStack placeholder;
        try {
            placeholder = buildUnknownItem(percent);
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("构造格内进度占位失败: " + exception.getMessage());
            }
            return false;
        }
        try {
            if (lastProgressSlot >= 0 && lastProgressSlot != activeSlot
                    && !revealedFlags[lastProgressSlot]) {
                inventory.setItem(lastProgressSlot, staticUnknownItem);
            }
            inventory.setItem(activeSlot, placeholder);
            return true;
        } catch (Throwable exception) {
            if (settings.debug) {
                plugin.getLogger().warning("刷新格内进度失败: " + exception.getMessage());
            }
            return false;
        }
    }

    /** 计算当前活动格位与独立进度，并只在该格变化时重写物品栏。 */
    protected void refreshSlotProgress() {
        if (!slotProgressEnabled || inventory == null || finished) {
            return;
        }
        // 活动格只在“揭示下一件”时前移；揭示数量没变时直接用上次的格位，
        // 省掉每 tick 的 nextFreeLootSlot 扫描，只比一次时间换算出的百分比。
        if (revealed == lastSlotProgressRevealed && lastProgressSlot >= 0) {
            // 百分比是整数，跨过 1% 边界之前结果必然相同；边界之间直接返回，
            // 把每 tick 的乘除/钳制降到约每 1% 一次。揭示、重排会重新校准时间点。
            if (elapsedMillis < nextSlotProgressAtMillis) {
                return;
            }
            int percent = currentItemProgressPercent();
            if (percent == lastSlotProgressPercent) {
                armNextSlotProgress(percent);
                return;
            }
            if (updateSlotProgress(lastProgressSlot, percent)) {
                lastSlotProgressPercent = percent;
                armNextSlotProgress(percent);
            }
            return;
        }
        int activeSlot = nextFreeLootSlot();
        int percent = currentItemProgressPercent();
        // 写入成功后才记录状态；临时写失败时下一 tick 仍会重试，不能把数字永久冻结。
        if (updateSlotProgress(activeSlot, percent)) {
            lastProgressSlot = activeSlot;
            lastSlotProgressPercent = percent;
            lastSlotProgressRevealed = revealed;
            armNextSlotProgress(percent);
        }
    }

    /**
     * 计算下一次可能跨过整数百分比的时间点。
     * 百分比公式为 floor(elapsed * 100 / duration) 后再钳制到 1–99，
     * 因此下一次变化发生在 elapsed >= ceil((percent + 1) * duration / 100)。
     * duration 由配置限制在 24 小时内，乘 100 不会溢出 long。
     */
    protected void armNextSlotProgress(int percent) {
        nextSlotProgressAtMillis = SessionProgress.nextSlotProgressAt(
                percent, currentItemStartMillis, currentItemDurationMillis);
    }

    protected void updateDisplay(double progress) {
        if (display == null) {
            return;
        }
        String text = messages.get("search.progress",
                "bar", display.barText(progress),
                "progress", String.valueOf(Text.percent(progress)));
        display.update(progress, text);
    }

    /**
     * 自动揭示时按 lootSlots 的排列顺序取“下一个还没揭示的格位”。
     * lootSlots 已经按 reveal-order 排好；不能直接用 lootSlots[revealed]：
     * 已揭示数量与格位下标不是一回事，重载/并发清理后可能跳格。
     * 游标只前进不回退：每个槽位最多被跳过一次，整体 O(45) 而不是每次 O(45²)。
     */
    protected int nextFreeLootSlot() {
        while (lootCursor < lootSlotCountUsed) {
            int slot = lootSlots[lootCursor];
            if (revealedFlags[slot]) {
                lootCursor++;
                continue;
            }
            return slot;
        }
        return -1;
    }

    /**
     * 自动入包后的展示副本：保留原物品图标、名称和附魔，只追加一行“已收入背包”。
     * 这里必须 clone，绝不能改 waitingItems 里的原物品，否则后续统计/日志会带上展示 lore。
     * <p>
     * 展示层异常不能中断发放：clone/ItemMeta 在第三方自定义物品上可能抛错，
     * 此时退化为一个独立的安全副本，绝不能让已经 revealed++ 的物品凭空消失。
     */
    protected ItemStack collectedDisplay(ItemStack item) {
        if (item == null) {
            return null;
        }
        ItemStack display;
        try {
            display = item.clone();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionRenderer.java:255", t);
            // 少数第三方 ItemStack 实现的 clone 会失败；用最基础的构造器保留材质与数量。
            try {
                display = new ItemStack(item.getType(), Math.max(1, item.getAmount()));
            } catch (Throwable alsoFailed) {
                // 连 Material 都不可读时返回 null，由调用方决定如何展示；发放仍使用原物品。
                return null;
            }
        }
        try {
            ItemMeta meta = display.getItemMeta();
            if (meta != null) {
                List<String> lore = meta.hasLore() ? new ArrayList<String>(meta.getLore())
                        : new ArrayList<String>();
                lore.add(Text.color("&a已收入背包"));
                meta.setLore(lore);
                display.setItemMeta(meta);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchSessionRenderer.java:273", t);
            // 展示副本失败时保留可用的基础副本，发放流程继续。
        }
        return display;
    }
}
