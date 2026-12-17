package com.xrsearch.testsupport;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFactory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.PluginManager;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * 测试用的极简 Bukkit 服务端桩。
 * <p>
 * 模拟纯 Java 单元测试需要的 Bukkit 静态入口（物品元数据、插件管理器、调度器），
 * 以及搜刮流程会用到的玩家/容器/世界接口；不模拟网络与真实实体 AI。
 * 真实服 GUI 观感仍由实机冒烟/回归验证。安装后可随时 {@link #uninstall()} 还原，避免影响其它测试类。
 */
public final class FakeBukkit {

    /** 供 PlayerState 查询世界的回调。 */
    interface WorldLookup {
        World world(String name);
    }

    private static Object originalServer;
    private static boolean installed;
    private static FakeScheduler scheduler;
    private static FakeWorlds worlds;
    private static ServerHandler serverHandler;
    private static final List<Object> EVENTS = Collections.synchronizedList(new ArrayList<Object>());
    private static volatile java.util.function.Consumer<Object> eventHook;

    private FakeBukkit() {
    }

    public static synchronized void install() {
        if (installed) {
            return;
        }
        try {
            Field field = Bukkit.class.getDeclaredField("server");
            field.setAccessible(true);
            originalServer = field.get(null);
            scheduler = new FakeScheduler();
            worlds = new FakeWorlds();
            EVENTS.clear();
            serverHandler = new ServerHandler();
            Object server = Proxy.newProxyInstance(FakeBukkit.class.getClassLoader(),
                    new Class<?>[]{Server.class}, serverHandler);
            field.set(null, server);
            installed = true;
        } catch (Throwable failure) {
            throw new IllegalStateException("无法安装测试用 Bukkit 桩", failure);
        }
    }

    public static synchronized void uninstall() {
        if (!installed) {
            return;
        }
        try {
            Field field = Bukkit.class.getDeclaredField("server");
            field.setAccessible(true);
            field.set(null, originalServer);
        } catch (Throwable ignored) {
            // 清理失败不阻断测试
        }
        serverHandler = null;
        worlds = null;
        eventHook = null;
        EVENTS.clear();
        installed = false;
    }

    public static synchronized FakeScheduler scheduler() {
        if (scheduler == null) {
            throw new IllegalStateException("FakeBukkit 尚未安装");
        }
        return scheduler;
    }

    public static synchronized FakeWorlds worlds() {
        if (worlds == null) {
            throw new IllegalStateException("FakeBukkit 尚未安装");
        }
        return worlds;
    }

    public static World world(String name) {
        return worlds().world(name);
    }

    public static List<Object> events() {
        return new ArrayList<Object>(EVENTS);
    }

    public static void clearEvents() {
        EVENTS.clear();
    }

    /** 安装事件监听钩子，用于在 callEvent 时检查/取消事件；传 null 清除。 */
    public static void setEventHook(java.util.function.Consumer<Object> hook) {
        eventHook = hook;
    }

    /** 创建一个已上线的测试玩家。 */
    public static Player createPlayer(String name, String worldName) {
        if (!installed || serverHandler == null) {
            throw new IllegalStateException("FakeBukkit 尚未安装");
        }
        final PlayerState state = new PlayerState(name, worldName, new WorldLookup() {
            @Override
            public World world(String world) {
                return FakeBukkit.world(world);
            }
        });
        final Player proxy = (Player) Proxy.newProxyInstance(FakeBukkit.class.getClassLoader(),
                new Class<?>[]{Player.class}, state);
        state.bind(proxy);
        serverHandler.players.put(state.uuid, proxy);
        serverHandler.states.put(state.uuid, state);
        return proxy;
    }

    public static PlayerState state(Player player) {
        if (!installed || serverHandler == null || player == null) {
            return null;
        }
        return serverHandler.states.get(player.getUniqueId());
    }

    public static ItemStack give(Player player, Material material, int amount) {
        ItemStack item = new ItemStack(material, amount);
        player.getInventory().addItem(item);
        return item;
    }

    /** 创建一个带独立可变元数据的 ItemMeta 代理。 */
    public static ItemMeta newItemMeta() {
        return proxy(ItemMeta.class, new MetaHandler());
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(FakeBukkit.class.getClassLoader(),
                new Class<?>[]{type}, handler));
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
        if (type == Collection.class || type == List.class) return Collections.emptyList();
        if (type == Map.class || type == HashMap.class) return new HashMap<Object, Object>();
        return null;
    }

    private static final class ServerHandler implements InvocationHandler {
        private final ItemFactory itemFactory = proxy(ItemFactory.class, new ItemFactoryHandler());
        private final Logger logger = Logger.getLogger("FakeBukkit");
        private final PluginManager pluginManager = proxy(PluginManager.class, new PluginManagerHandler());
        private final Map<UUID, Player> players = new LinkedHashMap<UUID, Player>();
        private final Map<UUID, PlayerState> states = new HashMap<UUID, PlayerState>();
        private final Object schedulerProxy = scheduler.proxy();

        private static OfflinePlayer offlinePlayerProxy(final UUID id) {
            return (OfflinePlayer) Proxy.newProxyInstance(FakeBukkit.class.getClassLoader(),
                    new Class<?>[]{OfflinePlayer.class}, new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            if ("getUniqueId".equals(n)) return id;
                            if ("getName".equals(n)) return "Offline-" + id.toString().substring(0, 8);
                            if ("hasPlayedBefore".equals(n) || "isOnline".equals(n) || "isOp".equals(n)) return Boolean.FALSE;
                            if ("equals".equals(n)) return Boolean.valueOf(proxy == (args == null ? null : args[0]));
                            if ("hashCode".equals(n)) return Integer.valueOf(id.hashCode());
                            if ("toString".equals(n)) return "FakeOfflinePlayer{" + id + "}";
                            Class<?> r = method.getReturnType();
                            if (r == boolean.class) return Boolean.FALSE;
                            if (r == int.class) return Integer.valueOf(0);
                            if (r == long.class) return Long.valueOf(0L);
                            if (r == double.class) return Double.valueOf(0.0D);
                            return null;
                        }
                    });
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            try {
                if ("getItemFactory".equals(name)) return itemFactory;
                if ("getLogger".equals(name)) return logger;
                if ("getName".equals(name)) return "FakeBukkit";
                if ("getVersion".equals(name)) return "1.8.8-R0.1-SNAPSHOT";
                if ("getBukkitVersion".equals(name)) return "1.8.8-R0.1-SNAPSHOT";
                if ("getScheduler".equals(name)) return schedulerProxy;
                if ("getPluginManager".equals(name)) return pluginManager;
                if ("getOnlinePlayers".equals(name)) return new ArrayList<Player>(players.values());
                if ("getWorlds".equals(name)) return new ArrayList<World>(Collections.singletonList(world("world")));
                if ("getWorld".equals(name)) {
                    return args != null && args.length > 0 && args[0] != null
                            ? FakeBukkit.world(String.valueOf(args[0])) : FakeBukkit.world("world");
                }
                if ("getOfflinePlayer".equals(name) && args != null && args.length > 0 && args[0] != null) {
                    UUID id = null;
                    if (args[0] instanceof UUID) {
                        id = (UUID) args[0];
                    } else if (args[0] instanceof String) {
                        for (Player player : players.values()) {
                            if (player.getName().equals(args[0])) {
                                id = player.getUniqueId();
                                break;
                            }
                        }
                        if (id == null) id = UUID.nameUUIDFromBytes(("OfflinePlayer:" + args[0]).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    }
                    if (id != null) {
                        Player online = players.get(id);
                        if (online != null) return online;
                        return offlinePlayerProxy(id);
                    }
                }
                if ("getPlayer".equals(name) || "getPlayerExact".equals(name)) {
                    if (args == null || args.length == 0 || args[0] == null) return null;
                    if (args[0] instanceof UUID) return players.get(args[0]);
                    if (args[0] instanceof String) {
                        for (Player player : players.values()) {
                            if (player.getName().equals(args[0])) return player;
                        }
                    }
                    return null;
                }
                if ("createInventory".equals(name)) {
                    InventoryHolder holder = args != null && args.length > 0 && args[0] instanceof InventoryHolder
                            ? (InventoryHolder) args[0] : null;
                    if (args != null && args.length >= 2 && args[1] instanceof Number) {
                        int size = ((Number) args[1]).intValue();
                        String title = args.length >= 3 && args[2] != null ? String.valueOf(args[2]) : "Container";
                        return new FakeInventory(holder, size, title);
                    }
                    if (args != null && args.length >= 2 && args[1] instanceof InventoryType) {
                        InventoryType type = (InventoryType) args[1];
                        return new FakeInventory(holder, type.getDefaultSize(), type.getDefaultTitle(), type);
                    }
                    return new FakeInventory(holder, 27, "Container");
                }
                if ("getServicesManager".equals(name)) return null;
                if ("getScheduler".equals(name)) return schedulerProxy;
                if ("dispatchCommand".equals(name)) return Boolean.TRUE;
                if ("isPrimaryThread".equals(name)) return Boolean.TRUE;
                if ("getMaxPlayers".equals(name)) return 100;
                if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
                if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(proxy));
                if ("toString".equals(name)) return "FakeBukkitServer";
            } catch (Throwable failure) {
                throw new IllegalStateException("FakeServer 处理失败: " + name, failure);
            }
            return defaultValue(method.getReturnType());
        }
    }

    private static final class PluginManagerHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("callEvent".equals(name) && args != null && args.length == 1 && args[0] != null) {
                java.util.function.Consumer<Object> hook = eventHook;
                if (hook != null) {
                    hook.accept(args[0]);
                }
                EVENTS.add(args[0]);
                return null;
            }
            if ("getPlugins".equals(name)) return new org.bukkit.plugin.Plugin[0];
            if ("isPluginEnabled".equals(name)) return Boolean.FALSE;
            if ("getPlugin".equals(name)) return null;
            if ("getPermission".equals(name)) return null;
            if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
            if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(proxy));
            if ("toString".equals(name)) return "FakePluginManager";
            return defaultValue(method.getReturnType());
        }
    }

    private static final class ItemFactoryHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("getItemMeta".equals(name)) return newItemMeta();
            if ("isApplicable".equals(name)) return Boolean.TRUE;
            if ("asMetaFor".equals(name)) return args[0];
            if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
            if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(proxy));
            if ("toString".equals(name)) return "FakeItemFactory";
            return defaultValue(method.getReturnType());
        }
    }

    private static final class MetaHandler implements InvocationHandler {
        private String displayName;
        private List<String> lore;
        private final Map<Object, Integer> enchants = new LinkedHashMap<Object, Integer>();
        private boolean unbreakable;

        private MetaHandler copy() {
            MetaHandler clone = new MetaHandler();
            clone.displayName = displayName;
            clone.lore = lore == null ? null : new ArrayList<String>(lore);
            clone.enchants.putAll(enchants);
            clone.unbreakable = unbreakable;
            return clone;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("clone".equals(name)) return proxy(ItemMeta.class, copy());
            if ("hasDisplayName".equals(name)) return Boolean.valueOf(displayName != null);
            if ("setDisplayName".equals(name)) { displayName = (String) args[0]; return null; }
            if ("getDisplayName".equals(name)) return displayName == null ? "" : displayName;
            if ("hasLore".equals(name)) return Boolean.valueOf(lore != null);
            if ("setLore".equals(name)) {
                @SuppressWarnings("unchecked")
                List<String> lines = (List<String>) args[0];
                lore = lines == null ? null : new ArrayList<String>(lines);
                return null;
            }
            if ("getLore".equals(name)) return lore == null ? null : new ArrayList<String>(lore);
            if ("hasEnchants".equals(name)) return Boolean.valueOf(!enchants.isEmpty());
            if ("getEnchants".equals(name)) return new LinkedHashMap<Object, Integer>(enchants);
            if ("addEnchant".equals(name)) {
                enchants.put(args[0], (Integer) args[1]);
                return Boolean.TRUE;
            }
            if ("removeEnchant".equals(name)) return enchants.remove(args[0]) != null ? Boolean.TRUE : Boolean.FALSE;
            if ("hasEnchant".equals(name)) return enchants.containsKey(args[0]);
            if ("getEnchantLevel".equals(name)) { Integer level = enchants.get(args[0]); return level == null ? Integer.valueOf(0) : level; }
            if ("isUnbreakable".equals(name)) return Boolean.valueOf(unbreakable);
            if ("setUnbreakable".equals(name)) { unbreakable = Boolean.TRUE.equals(args[0]); return null; }
            if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
            if ("hashCode".equals(name)) return Integer.valueOf(System.identityHashCode(proxy));
            if ("toString".equals(name)) return "FakeItemMeta(" + displayName + ")";
            return defaultValue(method.getReturnType());
        }
    }
}
