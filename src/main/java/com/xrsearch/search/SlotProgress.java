package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Compat;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.util.ItemUtil;
import com.xrsearch.util.MaterialCompat;
import com.xrsearch.util.ProgressColor;
import com.xrsearch.util.Text;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * 当前正在搜索的那一格的格内进度物品。
 * <p>
 * 原版物品栏没有“在图标中央写字”的接口。这里使用染色玻璃块/玻璃板 + 堆叠数量：
 * 只由 SearchSession 写入当前目标格；数量 1–99 会显示在格子右下角，
 * 100% 时由真实物品替换占位；其他未揭示格保持静态占位，不显示数字。
 * 到达阈值后换用配置中的另一种染色玻璃块/玻璃板。该方案不需要资源包，
 * 也不会像地图物品那样在物品栏里只显示默认纹理。
 */
public final class SlotProgress {

    private static final int MAX_PROGRESS = 99;

    private final XrSearchContext plugin;
    /**
     * 按百分比缓存 1–99 的成品物品。百分比范围固定且很小，使用数组而不是
     * ConcurrentHashMap：热路径上不再做 Integer 键装箱、哈希桶查找和节点遍历。
     * 只缓存模板，每次返回 clone，物品栏里的实例仍可被其它插件安全改写。
     */
    private volatile AtomicReferenceArray<ItemStack> cache =
            new AtomicReferenceArray<ItemStack>(MAX_PROGRESS + 1);
    /** 缓存对应的配置快照；重载后 Settings 换成新对象，这里自动失效重建。 */
    private volatile SettingsSnapshot cachedSettings;
    /** 只保护缓存换代；元素本身由 AtomicReferenceArray 提供安全发布。 */
    private final Object cacheLock = new Object();
    private volatile boolean amountWarningLogged = false;
    /** 1.20.5+ 的 setMaxStackSize 反射方法只解析一次，避免每个百分比都做一次 getMethod。 */
    private static volatile Method maxStackSizeMethod;
    private static volatile boolean maxStackSizeResolved = false;

    public SlotProgress(XrSearchContext plugin) {
        this.plugin = plugin;
    }

    /**
     * 清空缓存；配置重载后旧显示名/底色/自定义模型数据已经失效，
     * 继续保留只会让缓存表里堆着不会再命中的 ItemStack。
     */
    public void clearCache() {
        synchronized (cacheLock) {
            cache = new AtomicReferenceArray<ItemStack>(MAX_PROGRESS + 1);
            cachedSettings = null;
        }
    }

    /** 配置对象换代（重载）时清空缓存；同一代配置直接复用已建好的物品。 */
    private void ensureSettings(SettingsSnapshot settings) {
        if (cachedSettings == settings) {
            return;
        }
        synchronized (cacheLock) {
            if (cachedSettings != settings) {
                cache = new AtomicReferenceArray<ItemStack>(MAX_PROGRESS + 1);
                cachedSettings = settings;
            }
        }
    }

    /**
     * 取一个可放进格子的进度物品。返回 null 表示配置关闭或当前环境没有可用玻璃材质，
     * 调用方应回退到普通占位物品，不能让表现层异常影响搜刮逻辑。
     * <p>
     * 返回克隆：外部调用方可以安全修改返回值，缓存模板不会被污染。
     */
    public ItemStack create(Player player, SettingsSnapshot settings, int percent) {
        ItemStack template = createTemplate(player, settings, percent);
        return template == null ? null : template.clone();
    }

    /**
     * 热路径专用：直接返回缓存模板，不额外克隆。
     * <p>
     * 只允许 {@link SearchSession} 在 {@code Inventory#setItem} 中立即消费使用；
     * 调用方绝不能修改返回值。Bukkit 的 setItem 会把物品复制进容器镜像，
     * 这里省掉每次百分比刷新的一次 clone，同时仍保持公共 {@link #create} 的防污染契约。
     */
    ItemStack createForDisplay(Player player, SettingsSnapshot settings, int percent) {
        return createTemplate(player, settings, percent);
    }

    /**
     * 构建并缓存百分比模板。模板一旦发布到缓存就不再原地修改；
     * 调用方必须按 {@link #create} 或 {@link #createForDisplay} 的契约使用。
     */
    private ItemStack createTemplate(Player player, SettingsSnapshot settings, int percent) {
        if (player == null || settings == null || !settings.slotProgressEnabled) {
            return null;
        }
        int value = Math.max(1, Math.min(MAX_PROGRESS, percent));
        ensureSettings(settings);
        AtomicReferenceArray<ItemStack> snapshot = cache;
        ItemStack cached = snapshot.get(value);
        if (cached != null) {
            // 缓存模板只会被本类构建，理论上数量恒等于 value；1.8–1.12 可能把
            // 65–99 自动钳制为 64，这种情况仍视为有效缓存，不能每 tick 重建。
            // 若第三方插件曾原地改写模板数量，这里丢弃并重建，避免把错误数量
            // 继续发给所有玩家。65–99 也必须校验“value 或 64”，不能只看 >64。
            int cachedAmount = cached.getAmount();
            if (cachedAmount == value || (value > 64 && cachedAmount == 64)) {
                return cached;
            }
        }
        String background = settings.slotProgressBackground(value);
        String materialName = ProgressColor.glassMaterial(background, settings.placeholderShape);
        String display = buildDisplay(settings, value);
        Material material = MaterialCompat.firstOf(materialName, "GLASS_PANE", "STAINED_GLASS_PANE");
        if (material == null || material == Material.AIR) {
            return null;
        }
        ItemStack item = new ItemStack(material, 1);
        ItemMeta meta = item.getItemMeta();
        if (meta == null) {
            return null;
        }
        meta.setDisplayName(Text.color(display));
        meta.setLore(Arrays.asList(
                Text.color("&7搜索进度 &f" + value + "%"),
                Text.color("&8完成后显示物品")
        ));
        if (settings.searchingModelData > 0) {
            Compat.setCustomModelData(meta, settings.searchingModelData);
        }
        // 方法本身只解析一次；百分比缓存最多 99 次构建，也不应重复做反射查找。
        try {
            Method setMaxStackSize = resolveMaxStackSizeMethod();
            if (setMaxStackSize != null) {
                setMaxStackSize.invoke(meta, Integer.valueOf(MAX_PROGRESS));
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SlotProgress.java:147", t);
            // 旧版本没有该 API，保持默认堆叠上限。
        }
        item.setItemMeta(meta);
        // 1.8–1.12 的染色玻璃颜色保存在 data 值里；现代服务端自动忽略。
        ItemUtil.applyLegacyData(item, materialName);
        try {
            item.setAmount(value);
        } catch (Throwable failure) {
            // 少数旧服务端不允许自定义 GUI 里超过 64 的堆叠数量；保留 64 个并记录一次。
            try {
                item.setAmount(Math.min(value, 64));
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SlotProgress.java:159", t);
                return null;
            }
            if (value > 64 && !amountWarningLogged) {
                amountWarningLogged = true;
                plugin.getLogger().warning("当前服务端不支持单格 65–99 的堆叠数量，"
                        + "格内数字会在 64 封顶；请升级服务端或改用资源包方案。");
            }
        }
        if (item.getAmount() != value && value > 64 && !amountWarningLogged) {
            amountWarningLogged = true;
            plugin.getLogger().warning("服务端未接受 65–99 的堆叠上限，格内数字会在 64 封顶；"
                    + "已尝试 ItemMeta#setMaxStackSize(Integer)。");
        }
        // 最多 99 个键，不需要容量上限；重载时 ensureSettings/clearCache 会整体清空。
        // 只有配置代次没变时才写缓存：重载若刚好发生在构建期间，旧配置做出来的物品
        // 不能被塞进新代次的缓存，否则会一直显示过期的颜色/名字。没写进去的那一个照常返回。
        if (cachedSettings == settings && cache == snapshot) {
            snapshot.set(value, item);
        }
        return item;
    }

    /**
     * 解析 1.20.5+ 的堆叠上限方法。
     * <p>
     * 必须从公开接口 {@link ItemMeta} 查找：CraftMetaItem 实现类可能是包私有的，
     * 直接 meta.getClass().getMethod(...) 在部分服务端会因不可访问而静默失败。
     * 解析结果全局缓存；旧版本没有该方法时缓存 null，后续直接跳过。
     */
    private static Method resolveMaxStackSizeMethod() {
        if (maxStackSizeResolved) {
            return maxStackSizeMethod;
        }
        synchronized (SlotProgress.class) {
            if (!maxStackSizeResolved) {
                try {
                    maxStackSizeMethod = ItemMeta.class.getMethod("setMaxStackSize", Integer.class);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SlotProgress.java:197", t);
                    maxStackSizeMethod = null;
                }
                maxStackSizeResolved = true;
            }
        }
        return maxStackSizeMethod;
    }

    private static String buildDisplay(SettingsSnapshot settings, int value) {
        String display = settings.searchingName == null ? "&f%progress%" : settings.searchingName;
        if (display.contains("%progress%")) {
            return display.replace("%progress%", value + "%");
        }
        return display + " &7" + value + "%";
    }
}
