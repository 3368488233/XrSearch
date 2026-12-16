package com.xrsearch.testsupport;

import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 测试用玩家状态：可读写位置/背包/打开界面/权限/经验，记录收到的消息。
 */
public final class PlayerState implements InvocationHandler {

    public final UUID uuid = UUID.randomUUID();
    public final String name;
    private final FakeBukkit.WorldLookup worlds;
    public final FakePlayerInventory inventory;
    public final List<String> messages = Collections.synchronizedList(new ArrayList<String>());
    public final Set<String> deniedPermissions = new HashSet<String>();
    public final Set<String> grantedPermissions = new HashSet<String>();
    public final List<String> sounds = Collections.synchronizedList(new ArrayList<String>());
    public volatile boolean online = true;
    public volatile boolean sneaking = false;
    public volatile boolean op = false;
    public volatile boolean defaultPermission = true;
    public volatile String worldName;
    public volatile double x;
    public volatile double y;
    public volatile double z;
    public volatile float yaw;
    public volatile float pitch;
    public volatile int level = 0;
    public volatile float exp = 0.0F;
    public volatile int totalExperience = 0;
    public volatile int givenExp = 0;
    public volatile int closeCount = 0;
    public volatile FakeInventory openInventory;
    private Player player;

    PlayerState(String name, String worldName, FakeBukkit.WorldLookup worlds) {
        this.name = name == null ? "Tester" : name;
        this.worldName = worldName == null ? "world" : worldName;
        this.worlds = worlds;
        this.inventory = new FakePlayerInventory(this);
    }

    void bind(Player proxy) {
        this.player = proxy;
    }

    public Player player() {
        return player;
    }

    public HumanEntity humanEntity() {
        return player;
    }

    public Location location() {
        return new Location(worlds.world(worldName), x, y, z, yaw, pitch);
    }

    public void setLocation(double x, double y, double z) {
        this.x = x;
        this.y = y;
        this.z = z;
    }

    public void setWorld(String name) {
        this.worldName = name;
    }

    public InventoryView view() {
        return new InventoryView() {
            @Override
            public Inventory getTopInventory() {
                FakeInventory open = openInventory;
                return open == null ? new FakeInventory(null, 0, "none") : open;
            }

            @Override
            public Inventory getBottomInventory() {
                return inventory;
            }

            @Override
            public org.bukkit.entity.HumanEntity getPlayer() {
                return player;
            }

            @Override
            public InventoryType getType() {
                return InventoryType.CHEST;
            }
        };
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        String name = method.getName();
        try {
            if ("getName".equals(name) || "getDisplayName".equals(name)) return this.name;
            if ("getUniqueId".equals(name)) return uuid;
            if ("isOnline".equals(name)) return Boolean.valueOf(online);
            if ("isSneaking".equals(name)) return Boolean.valueOf(sneaking);
            if ("setSneaking".equals(name)) { sneaking = Boolean.TRUE.equals(args[0]); return null; }
            if ("isOp".equals(name)) return Boolean.valueOf(op);
            if ("setOp".equals(name)) { op = Boolean.TRUE.equals(args[0]); return null; }
            if ("hasPermission".equals(name)) {
                String permission = args != null && args.length > 0 && args[0] != null ? args[0].toString() : "";
                if (deniedPermissions.contains(permission)) return Boolean.FALSE;
                if (grantedPermissions.contains(permission)) return Boolean.TRUE;
                return Boolean.valueOf(defaultPermission);
            }
            if ("getWorld".equals(name)) return worlds.world(worldName);
            if ("getLocation".equals(name)) {
                if (args != null && args.length == 1 && args[0] instanceof Location) {
                    Location target = (Location) args[0];
                    target.setWorld(worlds.world(worldName));
                    target.setX(x);
                    target.setY(y);
                    target.setZ(z);
                    target.setYaw(yaw);
                    target.setPitch(pitch);
                    return target;
                }
                return location();
            }
            if ("getEyeLocation".equals(name)) {
                Location loc = location();
                loc.setY(y + 1.62D);
                return loc;
            }
            if ("getInventory".equals(name)) return inventory;
            if ("getItemInHand".equals(name)) return inventory.getItemInHand();
            if ("setItemInHand".equals(name)) { inventory.setItemInHand((ItemStack) args[0]); return null; }
            if ("getOpenInventory".equals(name)) return view();
            if ("openInventory".equals(name)) {
                Inventory target = args != null && args.length > 0 && args[0] instanceof Inventory
                        ? (Inventory) args[0] : null;
                if (target instanceof FakeInventory) {
                    openInventory = (FakeInventory) target;
                    openInventory.addViewer(humanEntity());
                }
                return null;
            }
            if ("closeInventory".equals(name)) {
                if (openInventory != null) {
                    openInventory.removeViewer(humanEntity());
                }
                openInventory = null;
                closeCount++;
                return null;
            }
            if ("sendMessage".equals(name)) {
                if (args != null && args.length > 0) {
                    if (args[0] instanceof String) {
                        messages.add((String) args[0]);
                    } else if (args[0] instanceof String[]) {
                        Collections.addAll(messages, (String[]) args[0]);
                    }
                }
                return null;
            }
            if ("getLevel".equals(name)) return level;
            if ("getExp".equals(name)) return exp;
            if ("setLevel".equals(name)) { level = ((Number) args[0]).intValue(); return null; }
            if ("setExp".equals(name)) { exp = ((Number) args[0]).floatValue(); return null; }
            if ("getTotalExperience".equals(name)) return totalExperience;
            if ("setTotalExperience".equals(name)) { totalExperience = ((Number) args[0]).intValue(); return null; }
            if ("giveExp".equals(name)) {
                int amount = args != null && args.length > 0 ? ((Number) args[0]).intValue() : 0;
                givenExp += amount;
                level += Math.max(0, amount / 10);
                return null;
            }
            if ("giveExpLevels".equals(name)) return null;
            if ("playSound".equals(name)) {
                sounds.add(args != null && args.length > 1 && args[1] != null ? String.valueOf(args[1]) : "");
                return null;
            }
            if ("getGameMode".equals(name)) return GameMode.SURVIVAL;
            if ("getHealth".equals(name)) return 20.0D;
            if ("getMaxHealth".equals(name)) return 20.0D;
            if ("getFoodLevel".equals(name)) return 20;
            if ("getMaxStackSize".equals(name)) return 64;
            if ("getServer".equals(name)) return org.bukkit.Bukkit.getServer();
            if ("getTargetBlock".equals(name)) return null;
            if ("getVehicle".equals(name)) return null;
            if ("isDead".equals(name)) return Boolean.FALSE;
            if ("isValid".equals(name)) return Boolean.TRUE;
            if ("isPermissionSet".equals(name)) return Boolean.TRUE;
            if ("getRemainingAir".equals(name)) return 300;
            if ("getMaximumAir".equals(name)) return 300;
            if ("getLastDamage".equals(name)) return 0.0D;
            if ("getNoDamageTicks".equals(name)) return 0;
            if ("getVelocity".equals(name)) return new org.bukkit.util.Vector();
            if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
            if ("hashCode".equals(name)) return Integer.valueOf(uuid.hashCode());
            if ("toString".equals(name)) return "FakePlayer(" + this.name + ")";
        } catch (Throwable failure) {
            throw new IllegalStateException("FakePlayer 处理失败: " + name, failure);
        }
        return defaultValue(method.getReturnType());
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0D);
        if (type == float.class) return Float.valueOf(0.0F);
        if (type == short.class) return Short.valueOf((short) 0);
        if (type == byte.class) return Byte.valueOf((byte) 0);
        if (type == char.class) return Character.valueOf('\0');
        return null;
    }
}
