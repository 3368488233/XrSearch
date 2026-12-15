package com.xrsearch.search;

import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * 搜刮界面的 Holder。
 * <p>
 * 通过它可以在 InventoryClickEvent 里判断「这个界面是不是搜刮界面」，
 * 从而避免和玩家自己的背包或其它插件的箱子混淆。
 */
public class SearchHolder implements InventoryHolder {

    private final SearchSession session;
    private Inventory inventory;

    public SearchHolder(SearchSession session) {
        this.session = session;
    }

    public void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    public SearchSession getSession() {
        return session;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }
}
