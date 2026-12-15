package com.xrsearch.api.event;

import com.xrsearch.loot.LootTable;
import com.xrsearch.search.SearchPoint;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * 玩家开始搜刮前触发。
 * <p>
 * 其它插件可以监听这个事件来做：
 * <ul>
 *   <li>限制某些区域不能搜刮</li>
 *   <li>根据玩家职业修改战利品表</li>
 *   <li>取消本次搜刮</li>
 * </ul>
 */
public class XrSearchEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final SearchPoint point;
    private final LootTable table;
    private boolean cancelled;

    public XrSearchEvent(Player player, SearchPoint point, LootTable table) {
        this.player = player;
        this.point = point;
        this.table = table;
    }

    public Player getPlayer() {
        return player;
    }

    public SearchPoint getPoint() {
        return point;
    }

    public LootTable getTable() {
        return table;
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
