package com.xrsearch.hook;

import com.xrsearch.XrSearch;
import org.bukkit.Bukkit;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;

/**
 * CraftEngine（CE）软挂钩。
 * <p>
 * 不把 CraftEngine 作为编译依赖，全部通过反射调用它的公开 API：
 * <ul>
 *   <li>CraftEngineBlocks.isCustomBlock(Block)</li>
 *   <li>CraftEngineBlocks.getCustomBlockState(Block)</li>
 *   <li>CraftEngineBlocks.remove(Block)</li>
 *   <li>CraftEngineItems.byId(String)</li>
 *   <li>CraftEngineItems.getCustomItemId(ItemStack)</li>
 *   <li>BukkitItemDefinition.buildBukkitItem()</li>
 * </ul>
 * 这样同一份 jar 可以在 1.8.8 到 26.4 上运行；没有安装 CE 或版本不匹配时
 * 会自动禁用本挂钩，不影响原版方块、ItemsAdder 等其它功能。
 */
public final class CraftEngineHook {

    private static XrSearch plugin;
    private static volatile boolean enabled;
    private static boolean attempted;
    private static boolean warned;
    private static long lastAttemptAt;
    private static Method isCustomBlockMethod;
    private static Method getCustomBlockStateMethod;
    private static Method stateOwnerMethod;
    private static Method holderValueMethod;
    private static Method definitionIdMethod;
    private static Method keyAsStringMethod;
    private static Method removeBlockMethod;
    private static Method getItemByIdMethod;
    private static Method getCustomItemIdMethod;
    private static Method buildItemMethod;
    private static Method buildItemPlayerMethod;

    private CraftEngineHook() {
    }

    /** 插件启动或重载时调用 */
    public static void init(XrSearch owner) {
        plugin = owner;
        enabled = false;
        attempted = false;
        warned = false;
        lastAttemptAt = 0L;
        isCustomBlockMethod = null;
        getCustomBlockStateMethod = null;
        stateOwnerMethod = null;
        holderValueMethod = null;
        definitionIdMethod = null;
        keyAsStringMethod = null;
        removeBlockMethod = null;
        getItemByIdMethod = null;
        getCustomItemIdMethod = null;
        buildItemMethod = null;
        buildItemPlayerMethod = null;
        tryInit();
    }

    /**
     * CraftEngine 可能在 XrSearch 之后才加载，因此不能只在 onEnable 判断一次。
     * 每次真正需要识别 CE 方块/物品时做一次轻量检查，失败后 5 秒内不重复刷日志。
     */
    private static boolean tryInit() {
        if (enabled) {
            return true;
        }
        if (plugin == null || !plugin.getSettings().craftEngineHook) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (attempted && now - lastAttemptAt < 5000L) {
            return false;
        }
        attempted = true;
        lastAttemptAt = now;
        if (Bukkit.getPluginManager().getPlugin("CraftEngine") == null) {
            return false;
        }
        try {
            Class<?> blocks = Class.forName("net.momirealms.craftengine.bukkit.api.CraftEngineBlocks");
            isCustomBlockMethod = blocks.getMethod("isCustomBlock", Block.class);
            getCustomBlockStateMethod = blocks.getMethod("getCustomBlockState", Block.class);
            removeBlockMethod = blocks.getMethod("remove", Block.class);

            // CE 的 API 没有 getBlockOwner(Block)：
            // getCustomBlockState(block) -> ImmutableBlockState.owner() -> Holder.value().id()
            Class<?> stateClass = getCustomBlockStateMethod.getReturnType();
            stateOwnerMethod = stateClass.getMethod("owner");
            Class<?> holderClass = stateOwnerMethod.getReturnType();
            holderValueMethod = holderClass.getMethod("value");
            // Holder.value() 的泛型在反射里会擦除成 Object，必须用真实 BlockDefinition 类取 id()
            Class<?> definitionClass = Class.forName("net.momirealms.craftengine.core.block.BlockDefinition");
            definitionIdMethod = definitionClass.getMethod("id");
            Class<?> keyClass = Class.forName("net.momirealms.craftengine.core.util.Key");
            keyAsStringMethod = keyClass.getMethod("asString");

            Class<?> items = Class.forName("net.momirealms.craftengine.bukkit.api.CraftEngineItems");
            getItemByIdMethod = items.getMethod("byId", String.class);
            getCustomItemIdMethod = items.getMethod("getCustomItemId", ItemStack.class);

            Class<?> itemDefinitionClass = getItemByIdMethod.getReturnType();
            buildItemMethod = itemDefinitionClass.getMethod("buildBukkitItem");
            try {
                buildItemPlayerMethod = itemDefinitionClass.getMethod("buildBukkitItem", Player.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:117", t);
                // 旧版 CE 没有带 Player 的重载，继续用无参构建
            }

            enabled = true;
            plugin.getLogger().info("已挂钩 CraftEngine，自定义方块可作为搜刮点，自定义物品可作为战利品。");
            return true;
        } catch (Throwable exception) {
            if (!warned) {
                warned = true;
                plugin.getLogger().warning("CraftEngine 挂钩失败（不影响其它功能）: " + exception.getMessage());
            }
            return false;
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    /** 是否为 CraftEngine 自定义方块 */
    public static boolean isCustomBlock(Block block) {
        if (block == null || !tryInit()) {
            return false;
        }
        try {
            Object result = isCustomBlockMethod.invoke(null, block);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:145", t);
            return false;
        }
    }

    /** 返回自定义方块 ID，例如 default:palm_log；不是自定义方块返回 null */
    public static String getCustomBlockId(Block block) {
        if (block == null || !isCustomBlock(block)) {
            return null;
        }
        try {
            Object state = getCustomBlockStateMethod.invoke(null, block);
            if (state == null) {
                return null;
            }
            Object holder = stateOwnerMethod.invoke(state);
            if (holder == null) {
                return null;
            }
            Object definition = holderValueMethod.invoke(holder);
            if (definition == null) {
                return null;
            }
            Object key = definitionIdMethod.invoke(definition);
            if (key == null) {
                return null;
            }
            Object id = keyAsStringMethod.invoke(key);
            return id == null ? null : String.valueOf(id);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:174", t);
            return null;
        }
    }

    /** 移除 CraftEngine 自定义方块；普通方块返回 false */
    public static boolean removeCustomBlock(Block block) {
        if (block == null || !isCustomBlock(block) || removeBlockMethod == null) {
            return false;
        }
        try {
            Object result = removeBlockMethod.invoke(null, block);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:187", t);
            return false;
        }
    }

    /**
     * 按 CraftEngine 自定义方块自动绑定配置查表名。
     * 支持带/不带 craftengine: 前缀，也支持只写路径。
     */
    public static String tableFor(Block block) {
        if (plugin == null || plugin.getSettings().craftEngineAutoLink.isEmpty()) {
            return null;
        }
        return tableForId(getCustomBlockId(block));
    }

    static String tableForId(String id) {
        if (id == null || id.isEmpty() || plugin == null) {
            return null;
        }
        Map<String, String> mappings = plugin.getSettings().craftEngineAutoLink;
        String key = id.toLowerCase(Locale.ROOT);
        String table = mappings.get(key);
        if (table == null && !key.startsWith("craftengine:")) {
            table = mappings.get("craftengine:" + key);
        }
        if (table == null && key.startsWith("craftengine:")) {
            table = mappings.get(key.substring("craftengine:".length()));
        }
        if (table == null) {
            int colon = key.indexOf(':');
            if (colon >= 0 && colon + 1 < key.length()) {
                table = mappings.get(key.substring(colon + 1));
            }
        }
        return table;
    }

    /** 返回物品对应的 CraftEngine 自定义物品 ID；普通物品返回 null */
    public static String getCustomItemId(ItemStack item) {
        if (item == null || !tryInit()) {
            return null;
        }
        try {
            Object key = getCustomItemIdMethod.invoke(null, item);
            if (key == null) {
                return null;
            }
            // CE 不同版本的返回类型可能是 String 或 Key；Key 必须调用 asString()，
            // 直接 String.valueOf 可能得到调试文本，导致物品无法按 ID 还原。
            if (keyAsStringMethod != null && keyAsStringMethod.getDeclaringClass().isInstance(key)) {
                try {
                    Object text = keyAsStringMethod.invoke(key);
                    if (text != null) {
                        return String.valueOf(text);
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:243", t);
                    // 回退 String.valueOf
                }
            }
            return String.valueOf(key);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:248", t);
            return null;
        }
    }

    /**
     * 通过 ID 构建一个 CraftEngine 自定义物品。
     *
     * @param id     例如 tutorial:topaz
     * @param amount 数量，超出堆叠上限时调用方会拆 stack
     * @return 构建失败返回 null
     */
    public static ItemStack createItem(String id, int amount) {
        return createItem(id, amount, null);
    }

    /**
     * 带玩家上下文构建，部分 CE 物品的客户端模型/数据需要玩家信息。
     */
    public static ItemStack createItem(String id, int amount, Player player) {
        if (id == null || id.trim().isEmpty() || !tryInit()) {
            return null;
        }
        try {
            Object definition = getItemByIdMethod.invoke(null, id.trim());
            if (definition == null) {
                return null;
            }
            Object built = null;
            if (player != null && buildItemPlayerMethod != null) {
                try {
                    built = buildItemPlayerMethod.invoke(definition, player);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:280", t);
                    // 退回无参构建
                }
            }
            if (built == null) {
                built = buildItemMethod.invoke(definition);
            }
            if (!(built instanceof ItemStack)) {
                return null;
            }
            ItemStack item = (ItemStack) built;
            int stack = Math.max(1, Math.min(amount, Math.max(1, item.getMaxStackSize())));
            item.setAmount(stack);
            return item;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/CraftEngineHook.java:294", t);
            return null;
        }
    }
}
