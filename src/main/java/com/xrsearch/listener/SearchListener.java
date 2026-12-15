package com.xrsearch.listener;

import com.xrsearch.XrSearch;
import com.xrsearch.gui.EditorHolder;
import com.xrsearch.search.SearchHolder;
import com.xrsearch.search.SearchManager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.InventoryHolder;

/**
 * 搜刮界面的事件监听。
 * <p>
 * 只做转发，具体逻辑在 SearchSession 里，
 * 这样界面逻辑和事件注册可以分开维护。
 */
public class SearchListener implements Listener {

    /** SearchManager 在插件生命周期内不会替换，监听器构造时缓存一次，点击热路径不再读插件 getter。 */
    private final SearchManager searchManager;

    public SearchListener(XrSearch plugin) {
        this.searchManager = plugin.getSearchManager();
    }

    /**
     * 结算放在 MONITOR：先让领地/保护插件取消点击，被取消的点击不再发物品。
     * 这是最后一道防复制边界，ignoreCancelled=true 会直接跳过已取消事件。
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onClick(InventoryClickEvent event) {
        // MONITOR 是最后一个优先级，且 ignoreCancelled=true：已经被领地/保护插件取消的点击
        // 不会进入这里，避免保护插件拦截后仍然取走战利品。
        searchManager.handleClick(event);
    }

    /**
     * 禁止拖拽物品进出搜刮/编辑器界面。
     * <p>
     * 只拦截点击不够：拖拽是独立事件，玩家可以把物品拖进 GUI 导致关闭时丢失，
     * 也可以绕过逐格收取逻辑把战利品拖走。这里统一取消，保持界面只读。
     */
    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        InventoryHolder holder = event.getView().getTopInventory().getHolder();
        if (holder instanceof SearchHolder || holder instanceof EditorHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        searchManager.handleClose(event);
    }
}
