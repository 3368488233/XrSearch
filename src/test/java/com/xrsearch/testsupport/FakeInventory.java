package com.xrsearch.testsupport;

import org.bukkit.Material;
import org.bukkit.entity.HumanEntity;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.ListIterator;

/**
 * 测试用背包实现：数组存储 + 复制语义，模拟 Bukkit 容器对 ItemStack 的隔离。
 * 只实现插件会用到的方法，其余按 Inventory 契约给出安全默认值。
 */
public class FakeInventory implements Inventory {

    protected final InventoryHolder holder;
    protected final int size;
    protected final String title;
    protected final InventoryType type;
    protected final ItemStack[] contents;
    protected final List<HumanEntity> viewers = new ArrayList<HumanEntity>();
    protected int maxStackSize = 64;

    public FakeInventory(InventoryHolder holder, int size, String title) {
        this(holder, size, title, InventoryType.CHEST);
    }

    public FakeInventory(InventoryHolder holder, int size, String title, InventoryType type) {
        this.holder = holder;
        this.size = size;
        this.title = title == null ? "Container" : title;
        this.type = type == null ? InventoryType.CHEST : type;
        this.contents = new ItemStack[size];
    }

    @Override
    public int getSize() {
        return size;
    }

    @Override
    public int getMaxStackSize() {
        return maxStackSize;
    }

    @Override
    public void setMaxStackSize(int size) {
        this.maxStackSize = Math.max(1, size);
    }

    @Override
    public String getName() {
        return title;
    }

    @Override
    public ItemStack getItem(int index) {
        if (index < 0 || index >= size) {
            return null;
        }
        return copy(contents[index]);
    }

    @Override
    public void setItem(int index, ItemStack item) {
        if (index < 0 || index >= size) {
            return;
        }
        contents[index] = copy(item);
    }

    @Override
    public HashMap<Integer, ItemStack> addItem(ItemStack... items) {
        HashMap<Integer, ItemStack> leftover = new HashMap<Integer, ItemStack>();
        if (items == null) {
            return leftover;
        }
        for (ItemStack raw : items) {
            if (raw == null || raw.getType() == Material.AIR || raw.getAmount() <= 0) {
                continue;
            }
            ItemStack item = copy(raw);
            int remaining = item.getAmount();
            // 先叠加同类物品
            for (int i = 0; i < size && remaining > 0; i++) {
                ItemStack slot = contents[i];
                if (slot == null || slot.getType() != item.getType()
                        || !slot.isSimilar(item) || slot.getAmount() >= maxStackSize) {
                    continue;
                }
                int move = Math.min(remaining, maxStackSize - slot.getAmount());
                slot.setAmount(slot.getAmount() + move);
                remaining -= move;
            }
            // 再找空格
            for (int i = 0; i < size && remaining > 0; i++) {
                if (contents[i] != null && contents[i].getType() != Material.AIR && contents[i].getAmount() > 0) {
                    continue;
                }
                int move = Math.min(remaining, maxStackSize);
                ItemStack placed = copy(item);
                placed.setAmount(move);
                contents[i] = placed;
                remaining -= move;
            }
            if (remaining > 0) {
                ItemStack rest = copy(item);
                rest.setAmount(remaining);
                leftover.put(size - leftover.size() - 1, rest);
            }
        }
        return leftover;
    }

    @Override
    public HashMap<Integer, ItemStack> removeItem(ItemStack... items) {
        HashMap<Integer, ItemStack> missing = new HashMap<Integer, ItemStack>();
        if (items == null) {
            return missing;
        }
        for (ItemStack raw : items) {
            if (raw == null || raw.getType() == Material.AIR) {
                continue;
            }
            int need = raw.getAmount();
            for (int i = 0; i < size && need > 0; i++) {
                ItemStack slot = contents[i];
                if (slot == null || slot.getType() != raw.getType() || !slot.isSimilar(raw)) {
                    continue;
                }
                int take = Math.min(need, slot.getAmount());
                slot.setAmount(slot.getAmount() - take);
                if (slot.getAmount() <= 0) {
                    contents[i] = null;
                }
                need -= take;
            }
            if (need > 0) {
                ItemStack rest = copy(raw);
                rest.setAmount(need);
                missing.put(size - missing.size() - 1, rest);
            }
        }
        return missing;
    }

    @Override
    public ItemStack[] getContents() {
        ItemStack[] copy = new ItemStack[size];
        for (int i = 0; i < size; i++) {
            copy[i] = copy(contents[i]);
        }
        return copy;
    }

    @Override
    public void setContents(ItemStack[] items) {
        Arrays.fill(contents, null);
        if (items == null) {
            return;
        }
        for (int i = 0; i < Math.min(size, items.length); i++) {
            contents[i] = copy(items[i]);
        }
    }

    @Override
    public boolean contains(int materialId) {
        for (ItemStack item : contents) {
            if (item != null && item.getTypeId() == materialId && item.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean contains(Material material) {
        for (ItemStack item : contents) {
            if (item != null && item.getType() == material && item.getAmount() > 0) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean contains(ItemStack item) {
        return item != null && contains(item.getType());
    }

    @Override
    public boolean contains(int materialId, int amount) {
        return count(materialId) >= amount;
    }

    @Override
    public boolean contains(Material material, int amount) {
        return count(material) >= amount;
    }

    @Override
    public boolean contains(ItemStack item, int amount) {
        return item != null && contains(item.getType(), amount);
    }

    @Override
    public boolean containsAtLeast(ItemStack item, int amount) {
        return item != null && contains(item.getType(), amount);
    }

    private int count(Material material) {
        int total = 0;
        for (ItemStack item : contents) {
            if (item != null && item.getType() == material) {
                total += item.getAmount();
            }
        }
        return total;
    }

    private int count(int id) {
        int total = 0;
        for (ItemStack item : contents) {
            if (item != null && item.getTypeId() == id) {
                total += item.getAmount();
            }
        }
        return total;
    }

    @Override
    public HashMap<Integer, ? extends ItemStack> all(int materialId) {
        HashMap<Integer, ItemStack> found = new HashMap<Integer, ItemStack>();
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getTypeId() == materialId) {
                found.put(i, copy(contents[i]));
            }
        }
        return found;
    }

    @Override
    public HashMap<Integer, ? extends ItemStack> all(Material material) {
        HashMap<Integer, ItemStack> found = new HashMap<Integer, ItemStack>();
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getType() == material) {
                found.put(i, copy(contents[i]));
            }
        }
        return found;
    }

    @Override
    public HashMap<Integer, ? extends ItemStack> all(ItemStack item) {
        return item == null ? new HashMap<Integer, ItemStack>() : all(item.getType());
    }

    @Override
    public int first(int materialId) {
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getTypeId() == materialId) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int first(Material material) {
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getType() == material) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int first(ItemStack item) {
        return item == null ? -1 : first(item.getType());
    }

    @Override
    public int firstEmpty() {
        for (int i = 0; i < size; i++) {
            if (contents[i] == null || contents[i].getType() == Material.AIR || contents[i].getAmount() <= 0) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public void remove(int materialId) {
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getTypeId() == materialId) {
                contents[i] = null;
            }
        }
    }

    @Override
    public void remove(Material material) {
        for (int i = 0; i < size; i++) {
            if (contents[i] != null && contents[i].getType() == material) {
                contents[i] = null;
            }
        }
    }

    @Override
    public void remove(ItemStack item) {
        if (item != null) {
            remove(item.getType());
        }
    }

    @Override
    public void clear(int index) {
        if (index >= 0 && index < size) {
            contents[index] = null;
        }
    }

    @Override
    public void clear() {
        Arrays.fill(contents, null);
    }

    @Override
    public List<HumanEntity> getViewers() {
        return new ArrayList<HumanEntity>(viewers);
    }

    public void addViewer(HumanEntity viewer) {
        if (viewer != null && !viewers.contains(viewer)) {
            viewers.add(viewer);
        }
    }

    public void removeViewer(HumanEntity viewer) {
        viewers.remove(viewer);
    }

    @Override
    public String getTitle() {
        return title;
    }

    @Override
    public InventoryType getType() {
        return type;
    }

    @Override
    public InventoryHolder getHolder() {
        return holder;
    }

    @Override
    public ListIterator<ItemStack> iterator() {
        return Arrays.asList(getContents()).listIterator();
    }

    @Override
    public ListIterator<ItemStack> iterator(int index) {
        return Arrays.asList(getContents()).listIterator(index);
    }

    private static ItemStack copy(ItemStack item) {
        return item == null ? null : item.clone();
    }
}
