package com.xrsearch.testsupport;

import org.bukkit.Material;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.util.HashMap;
import java.util.List;
import java.util.ListIterator;

/**
 * 测试用玩家背包：内部复用 FakeInventory 容器语义，额外提供手持/盔甲槽。
 * PlayerInventory#getHolder 在 1.8.8 返回 HumanEntity，故不继承 FakeInventory。
 */
public final class FakePlayerInventory implements PlayerInventory {

    private final PlayerState state;
    private final FakeInventory delegate;
    private final ItemStack[] armor = new ItemStack[4];
    private ItemStack hand;
    private int heldSlot = 0;

    FakePlayerInventory(PlayerState state) {
        this.state = state;
        this.delegate = new FakeInventory(null, 36, "PlayerInventory");
    }

    public FakeInventory delegate() {
        return delegate;
    }

    @Override
    public HumanEntity getHolder() {
        return state.humanEntity();
    }

    @Override public int getSize() { return delegate.getSize(); }
    @Override public int getMaxStackSize() { return delegate.getMaxStackSize(); }
    @Override public void setMaxStackSize(int size) { delegate.setMaxStackSize(size); }
    @Override public String getName() { return delegate.getName(); }
    @Override public ItemStack getItem(int index) { return delegate.getItem(index); }
    @Override public void setItem(int index, ItemStack item) { delegate.setItem(index, item); }
    @Override public HashMap<Integer, ItemStack> addItem(ItemStack... items) { return delegate.addItem(items); }
    @Override public HashMap<Integer, ItemStack> removeItem(ItemStack... items) { return delegate.removeItem(items); }
    @Override public ItemStack[] getContents() { return delegate.getContents(); }
    @Override public void setContents(ItemStack[] items) { delegate.setContents(items); }
    @Override public boolean contains(int materialId) { return delegate.contains(materialId); }
    @Override public boolean contains(Material material) { return delegate.contains(material); }
    @Override public boolean contains(ItemStack item) { return delegate.contains(item); }
    @Override public boolean contains(int materialId, int amount) { return delegate.contains(materialId, amount); }
    @Override public boolean contains(Material material, int amount) { return delegate.contains(material, amount); }
    @Override public boolean contains(ItemStack item, int amount) { return delegate.contains(item, amount); }
    @Override public boolean containsAtLeast(ItemStack item, int amount) { return delegate.containsAtLeast(item, amount); }
    @Override public HashMap<Integer, ? extends ItemStack> all(int materialId) { return delegate.all(materialId); }
    @Override public HashMap<Integer, ? extends ItemStack> all(Material material) { return delegate.all(material); }
    @Override public HashMap<Integer, ? extends ItemStack> all(ItemStack item) { return delegate.all(item); }
    @Override public int first(int materialId) { return delegate.first(materialId); }
    @Override public int first(Material material) { return delegate.first(material); }
    @Override public int first(ItemStack item) { return delegate.first(item); }
    @Override public int firstEmpty() { return delegate.firstEmpty(); }
    @Override public void remove(int materialId) { delegate.remove(materialId); }
    @Override public void remove(Material material) { delegate.remove(material); }
    @Override public void remove(ItemStack item) { delegate.remove(item); }
    @Override public void clear(int index) { delegate.clear(index); }
    @Override public void clear() { delegate.clear(); }
    @Override public List<HumanEntity> getViewers() { return delegate.getViewers(); }
    @Override public String getTitle() { return delegate.getTitle(); }
    @Override public InventoryType getType() { return delegate.getType(); }
    @Override public ListIterator<ItemStack> iterator() { return delegate.iterator(); }
    @Override public ListIterator<ItemStack> iterator(int index) { return delegate.iterator(index); }

    @Override
    public ItemStack[] getArmorContents() {
        return armor.clone();
    }

    @Override public ItemStack getHelmet() { return armor[3]; }
    @Override public ItemStack getChestplate() { return armor[2]; }
    @Override public ItemStack getLeggings() { return armor[1]; }
    @Override public ItemStack getBoots() { return armor[0]; }

    @Override
    public void setArmorContents(ItemStack[] items) {
        for (int i = 0; i < armor.length; i++) {
            armor[i] = items != null && i < items.length && items[i] != null ? items[i].clone() : null;
        }
    }

    @Override public void setHelmet(ItemStack item) { armor[3] = item; }
    @Override public void setChestplate(ItemStack item) { armor[2] = item; }
    @Override public void setLeggings(ItemStack item) { armor[1] = item; }
    @Override public void setBoots(ItemStack item) { armor[0] = item; }

    @Override
    public ItemStack getItemInHand() {
        return hand == null ? null : hand.clone();
    }

    @Override
    public void setItemInHand(ItemStack item) {
        hand = item == null ? null : item.clone();
    }

    @Override public int getHeldItemSlot() { return heldSlot; }
    @Override public void setHeldItemSlot(int slot) { heldSlot = Math.max(0, Math.min(8, slot)); }

    @Override
    public int clear(int id, int data) {
        int removed = 0;
        for (int i = 0; i < delegate.getSize(); i++) {
            ItemStack item = delegate.getItem(i);
            if (item != null && item.getTypeId() == id) {
                removed += item.getAmount();
                delegate.clear(i);
            }
        }
        return removed;
    }
}
