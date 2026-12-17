package com.xrsearch.config;

import com.xrsearch.util.Text;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 不可变配置快照。
 * <p>
 * {@link Settings} 只负责从 YAML 读取并校验；真正交给运行期使用的是本类。
 * 所有字段均为 final，集合在构造时做防御性复制并包成只读视图，因此
 * {@code /xrs reload} 可以原子替换引用，旧会话继续持有旧快照而不会读到半新半旧的数据。
 */
public final class SettingsSnapshot {

    public final int configVersion;
    public final boolean debug;
    public final long saveInterval;

    public final long defaultSearchMillis;
    public final int revealInterval;
    public final boolean requireEmptyHand;
    public final boolean sneakToLoot;
    public final double cancelMoveDistance;
    public final boolean cancelOnDamage;
    public final double cancelDamageThreshold;
    public final boolean autoCollect;
    public final String closeAction;
    public final String progressDisplay;
    public final String barSymbol;
    public final int barLength;
    public final String barFilledColor;
    public final String barEmptyColor;
    public final boolean breakBlockAfterLoot;
    public final Map<String, String> sounds;
    public final boolean particlesEnabled;
    public final String revealParticle;
    public final String finishParticle;
    public final Set<Material> allowedBlocks;
    public final Map<String, Double> qualitySpeeds;
    public final Map<String, Double> speedPermissions;
    public final String slotPlacement;
    public final String revealOrder;
    public final String searchingMaterial;
    public final String placeholderShape;
    public final String searchingName;
    public final int searchingModelData;
    public final boolean slotProgressEnabled;
    public final String slotProgressBackground;
    public final List<Settings.SlotProgressThreshold> slotProgressThresholds;

    public final boolean protectExplosion;
    public final boolean protectPiston;
    public final boolean protectHopper;
    public final boolean protectLiquid;
    public final boolean protectFire;
    public final boolean protectBlockPlace;
    public final boolean adminBreak;

    public final String storageType;
    public final String h2File;
    public final String mysqlHost;
    public final int mysqlPort;
    public final String mysqlDatabase;
    public final String mysqlUsername;
    public final String mysqlPassword;
    public final String mysqlPrefix;
    public final boolean mysqlSsl;
    public final String mysqlServerTimezone;
    public final int mysqlPoolSize;

    public final boolean economyEnabled;
    public final boolean placeholderEnabled;
    public final boolean itemsAdderHook;
    public final boolean craftEngineHook;
    public final boolean worldGuardHook;
    public final Map<String, String> itemsAdderAutoLink;
    public final Map<String, String> craftEngineAutoLink;

    public final boolean webEditorEnabled;
    public final String webEditorBind;
    public final int webEditorPort;
    public final String webEditorToken;
    public final boolean webEditorAllowRemote;
    public final String webEditorPublicUrl;

    public final boolean globalLootEnabled;
    public final List<String> globalLootTables;

    private final JavaPlugin plugin;

    private SettingsSnapshot(JavaPlugin plugin, Settings source) {
        this.plugin = plugin;
        this.configVersion = source.configVersion;
        this.debug = source.debug;
        this.saveInterval = source.saveInterval;

        this.defaultSearchMillis = source.defaultSearchMillis;
        this.revealInterval = source.revealInterval;
        this.requireEmptyHand = source.requireEmptyHand;
        this.sneakToLoot = source.sneakToLoot;
        this.cancelMoveDistance = source.cancelMoveDistance;
        this.cancelOnDamage = source.cancelOnDamage;
        this.cancelDamageThreshold = source.cancelDamageThreshold;
        this.autoCollect = source.autoCollect;
        this.closeAction = source.closeAction;
        this.progressDisplay = source.progressDisplay;
        this.barSymbol = source.barSymbol;
        this.barLength = source.barLength;
        this.barFilledColor = source.barFilledColor;
        this.barEmptyColor = source.barEmptyColor;
        this.breakBlockAfterLoot = source.breakBlockAfterLoot;
        this.sounds = immutableMap(source.sounds);
        this.particlesEnabled = source.particlesEnabled;
        this.revealParticle = source.revealParticle;
        this.finishParticle = source.finishParticle;
        this.allowedBlocks = Collections.unmodifiableSet(new HashSet<Material>(source.allowedBlocks));
        this.qualitySpeeds = immutableMap(source.qualitySpeeds);
        this.speedPermissions = immutableMap(source.speedPermissions);
        this.slotPlacement = source.slotPlacement;
        this.revealOrder = source.revealOrder;
        this.searchingMaterial = source.searchingMaterial;
        this.placeholderShape = source.placeholderShape;
        this.searchingName = source.searchingName;
        this.searchingModelData = source.searchingModelData;
        this.slotProgressEnabled = source.slotProgressEnabled;
        this.slotProgressBackground = source.slotProgressBackground;
        this.slotProgressThresholds = Collections.unmodifiableList(
                new ArrayList<Settings.SlotProgressThreshold>(source.slotProgressThresholds));

        this.protectExplosion = source.protectExplosion;
        this.protectPiston = source.protectPiston;
        this.protectHopper = source.protectHopper;
        this.protectLiquid = source.protectLiquid;
        this.protectFire = source.protectFire;
        this.protectBlockPlace = source.protectBlockPlace;
        this.adminBreak = source.adminBreak;

        this.storageType = source.storageType;
        this.h2File = source.h2File;
        this.mysqlHost = source.mysqlHost;
        this.mysqlPort = source.mysqlPort;
        this.mysqlDatabase = source.mysqlDatabase;
        this.mysqlUsername = source.mysqlUsername;
        this.mysqlPassword = source.mysqlPassword;
        this.mysqlPrefix = source.mysqlPrefix;
        this.mysqlSsl = source.mysqlSsl;
        this.mysqlServerTimezone = source.mysqlServerTimezone == null || source.mysqlServerTimezone.trim().isEmpty()
                ? "Asia/Shanghai" : source.mysqlServerTimezone;
        this.mysqlPoolSize = source.mysqlPoolSize;

        this.economyEnabled = source.economyEnabled;
        this.placeholderEnabled = source.placeholderEnabled;
        this.itemsAdderHook = source.itemsAdderHook;
        this.craftEngineHook = source.craftEngineHook;
        this.worldGuardHook = source.worldGuardHook;
        this.itemsAdderAutoLink = immutableMap(source.itemsAdderAutoLink);
        this.craftEngineAutoLink = immutableMap(source.craftEngineAutoLink);

        this.webEditorEnabled = source.webEditorEnabled;
        this.webEditorBind = source.webEditorBind;
        this.webEditorPort = source.webEditorPort;
        this.webEditorToken = source.webEditorToken;
        this.webEditorAllowRemote = source.webEditorAllowRemote;
        this.webEditorPublicUrl = source.webEditorPublicUrl;

        this.globalLootEnabled = source.globalLootEnabled;
        this.globalLootTables = Collections.unmodifiableList(
                new ArrayList<String>(source.globalLootTables));
    }

    /** 从 config.yml 读取一份新快照；不修改任何已发布的旧快照。 */
    public static SettingsSnapshot load(JavaPlugin plugin) {
        Settings loader = new Settings(plugin);
        loader.load();
        return new SettingsSnapshot(plugin, loader);
    }

    /** P0-02：用异步线程已读取的独立 FileConfiguration 构建快照，不触碰插件主线程配置对象。 */
    public static SettingsSnapshot load(JavaPlugin plugin, org.bukkit.configuration.file.FileConfiguration config) {
        Settings loader = new Settings(plugin, config);
        loader.load();
        return new SettingsSnapshot(plugin, loader);
    }

    private static <K, V> Map<K, V> immutableMap(Map<K, V> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<K, V>(source));
    }

    /** 返回某个进度值应使用的底色；阈值为空时使用基础底色。 */
    public String slotProgressBackground(int percent) {
        String result = slotProgressBackground;
        for (Settings.SlotProgressThreshold threshold : slotProgressThresholds) {
            if (percent >= threshold.percent) {
                result = threshold.background;
            } else {
                break;
            }
        }
        return result;
    }

    /** 读取某个音效名，没有则返回空串。 */
    public String sound(String key) {
        String value = sounds.get(key.toLowerCase(Locale.ROOT));
        return value == null ? "" : value;
    }

    /** 判断某个方块能否被绑定为搜刮点。 */
    public boolean isAllowedBlock(Material material) {
        return material != null && material != Material.AIR && allowedBlocks.contains(material);
    }

    /** 玩家当前权限对应的搜刮速度倍数（取最高值）。 */
    public double speedMultiplier(Player player) {
        double multiplier = 1.0D;
        if (player == null || speedPermissions.isEmpty()) {
            return multiplier;
        }
        for (Map.Entry<String, Double> entry : speedPermissions.entrySet()) {
            try {
                if (player.hasPermission(entry.getKey()) && entry.getValue() > multiplier) {
                    multiplier = entry.getValue();
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/config/SettingsSnapshot.java:235", t);
                // 非法权限节点不应打断搜刮，配置读取阶段已做长度限制。
            }
        }
        return multiplier;
    }

    /** 品质对应的时间倍数。 */
    public double qualityMultiplier(String quality) {
        if (quality == null || qualitySpeeds.isEmpty()) {
            return 1.0D;
        }
        Double value = qualitySpeeds.get(quality.toUpperCase(Locale.ROOT));
        return value == null || value.isNaN() || value.isInfinite()
                ? 1.0D : Math.max(0.1D, value);
    }

    public void debug(String message) {
        if (debug) {
            plugin.getLogger().info("[调试] " + Text.strip(message));
        }
    }
}
