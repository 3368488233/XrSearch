package com.xrsearch.api.event;

import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;

import java.util.List;

/**
 * 战利品生成后、真正发放前触发。
 * <p>
 * 可以在这里增删物品、修改金钱与经验，或者直接取消本次搜刮。
 */
public class XrLootEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final LootTable table;
    private final RollResult result;
    private boolean cancelled;

    public XrLootEvent(Player player, LootTable table, RollResult result) {
        this.player = player;
        this.table = table;
        this.result = result;
    }

    public Player getPlayer() {
        return player;
    }

    public LootTable getTable() {
        return table;
    }

    public RollResult getResult() {
        return result;
    }

    /**
     * 返回本次战利品的可变列表；监听器可以增删元素，事件结束后由会话消费。
     * <p>
     * 这是历史公开契约，1.5.40 保持不变；需要只读快照的调用方请自行
     * {@code new ArrayList<>(getItems())}。列表元素仍是 ItemStack，修改前
     * 建议先 clone，避免影响抽取器的内部结果。
     */
    public List<ItemStack> getItems() {
        return result.getItems();
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
