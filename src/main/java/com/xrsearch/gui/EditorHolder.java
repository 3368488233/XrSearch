package com.xrsearch.gui;

import com.xrsearch.loot.LootTable;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;

/**
 * 编辑器界面的 Holder。
 * 记录当前编辑的是哪张表、哪个页面、哪一条战利品。
 */
public class EditorHolder implements InventoryHolder {

    /** 界面类型 */
    public enum Type {
        /** 主界面：战利品条目列表 */
        MAIN,
        /** 设置界面：冷却、模式、花费等 */
        SETTINGS,
        /** 单条战利品编辑界面 */
        ENTRY
    }

    private final LootTable table;
    private final Type type;
    private final int entryIndex;
    private final int page;
    private Inventory inventory;

    public EditorHolder(LootTable table, Type type, int entryIndex, int page) {
        this.table = table;
        this.type = type;
        this.entryIndex = entryIndex;
        this.page = page;
    }

    public void setInventory(Inventory inventory) {
        this.inventory = inventory;
    }

    @Override
    public Inventory getInventory() {
        return inventory;
    }

    public LootTable getTable() {
        return table;
    }

    public Type getType() {
        return type;
    }

    public int getEntryIndex() {
        return entryIndex;
    }

    public int getPage() {
        return page;
    }
}
