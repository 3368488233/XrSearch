package com.xrsearch.search;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 搜刮点。
 * <p>
 * 代表世界中的一个方块坐标，绑定到某张战利品表。
 * 数据保存在 points.yml 中。
 */
public class SearchPoint {

    /** 单个点位最多绑定的战利品表数量；与解析/保存/抽取上限保持一致。 */
    public static final int MAX_TABLES = 16;
    /** 逗号分隔表名串的总长度上限：16 张表 × 64 字符 + 15 个逗号，避免手工配置用超长串拖慢解析。 */
    public static final int MAX_TABLE_SPEC_LENGTH = MAX_TABLES * 64 + (MAX_TABLES - 1);

    private final String world;
    private final int x;
    private final int y;
    private final int z;
    /** 真实点位的缓存键；虚拟点仍由 keyOverride 覆盖 */
    private final String pointKey;
    /** 表名与解析后的列表作为一个整体替换，避免读到“新表名 + 旧列表”的中间态 */
    private volatile TableBinding binding = TableBinding.of("");
    private volatile String tier = "";
    private volatile boolean enabled = true;
    /** 全局模式下的下次可搜刮时间戳 */
    private volatile long globalResetAt = 0L;
    /** 虚拟搜刮点（预览/CE/IA 自动绑定方块）使用的独立键 */
    private volatile String keyOverride;
    /** 虚拟搜刮点的实际位置（不写入 points.yml） */
    private volatile Location virtualLocation;
    private volatile boolean virtual;
    /** 预览来源（/xrs touch）：不记冷却、不检查空手 */
    private volatile boolean preview;

    public SearchPoint(String world, int x, int y, int z, String table) {
        this.world = world;
        this.x = x;
        this.y = y;
        this.z = z;
        this.pointKey = keyOf(world, x, y, z);
        // 构造器直接初始化绑定，不调用可覆盖实例方法，避免 JDK 21 this-escape 警告。
        this.binding = TableBinding.of(table);
    }

    /**
     * 创建一个不写入 points.yml 的虚拟搜刮点。
     * 用于 /xrs touch 预览、CE/IA 自动绑定方块等没有普通点位记录的对象。
     */
    public static SearchPoint virtual(String key, Location location, String table, boolean preview) {
        Location safe = location == null ? new Location(null, 0, 0, 0) : location;
        SearchPoint point = new SearchPoint(
                safe.getWorld() == null ? "" : safe.getWorld().getName(),
                safe.getBlockX(), safe.getBlockY(), safe.getBlockZ(), table);
        String cleanKey = key == null ? "" : key.trim();
        if (cleanKey.isEmpty()) {
            cleanKey = "virtual:" + java.util.UUID.randomUUID();
        } else if (cleanKey.length() > 255) {
            // 冷却表的 point_key 是 VARCHAR(255)；超长外部键不能直接落库。
            // 单纯截断会让两个长 ID 共用同一份冷却，用原键 SHA-256 的前 16 位十六进制做后缀。
            cleanKey = clampKey(cleanKey);
        }
        point.keyOverride = cleanKey;
        point.virtualLocation = location == null ? null : location.clone();
        point.virtual = true;
        point.preview = preview;
        return point;
    }

    /** 与构造函数一致的存储键；长世界名也会走哈希截断，避免查询与写入使用不同键。 */
    public static String keyOf(String world, int x, int y, int z) {
        return clampKey(world + ":" + x + ":" + y + ":" + z);
    }

    private static String clampKey(String key) {
        if (key == null) {
            return "";
        }
        if (key.length() <= 255) {
            return key;
        }
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder suffix = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                suffix.append(String.format("%02x", hash[i] & 0xFF));
            }
            return key.substring(0, 255 - 1 - suffix.length()) + ":" + suffix;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/SearchPoint.java:96", t);
            return key.substring(0, 255);
        }
    }

    /** 唯一键：world:x:y:z；虚拟点返回自定义键 */
    public String key() {
        if (keyOverride != null) {
            return keyOverride;
        }
        return pointKey;
    }

    /** 转成 Bukkit Location */
    public Location toLocation() {
        if (virtualLocation != null) {
            // 虚拟点可能只有相对坐标而没有世界；返回 null 让调用方跳过方块操作。
            return virtualLocation.getWorld() == null ? null : virtualLocation.clone();
        }
        World bukkitWorld = Bukkit.getWorld(world);
        if (bukkitWorld == null) {
            return null;
        }
        return new Location(bukkitWorld, x + 0.5D, y + 0.5D, z + 0.5D);
    }

    /** 是否为虚拟点（不占方块、不写 points.yml） */
    public boolean isVirtual() {
        return virtual;
    }

    /** 是否为预览来源（/xrs touch） */
    public boolean isPreview() {
        return preview;
    }

    public String getWorld() {
        return world;
    }

    public int getX() {
        return x;
    }

    public int getY() {
        return y;
    }

    public int getZ() {
        return z;
    }

    public String getTable() {
        return binding.table;
    }

    /**
     * 解析绑定的战利品表列表。
     * 支持用英文逗号绑定多张表，例如 civilian,mining_loot。
     * <p>
     * 返回的是只读缓存，调用方不要修改；需要改动时先复制。
     */
    public java.util.List<String> getTableNames() {
        return binding.names;
    }

    /** 第一张表，用于冷却、权限、花费等主属性 */
    public String getPrimaryTable() {
        TableBinding snapshot = binding;
        return snapshot.names.isEmpty() ? snapshot.table : snapshot.names.get(0);
    }

    /** 运行期改绑；声明 final 防止子类覆盖在构造期间被提前调用。 */
    public final void setTable(String table) {
        binding = TableBinding.of(table);
    }

    /** 规范化逗号分隔的表名列表，供绑定/自动扫描比较与保存使用 */
    public static String canonicalTable(String table) {
        return TableBinding.of(table).table;
    }

    public String getTier() {
        return tier;
    }

    public void setTier(String tier) {
        String clean = tier == null ? "" : tier;
        this.tier = clean.length() > 64 ? clean.substring(0, 64) : clean;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public long getGlobalResetAt() {
        return globalResetAt;
    }

    public void setGlobalResetAt(long globalResetAt) {
        // 负数/溢出值没有业务含义；统一归零，避免 remaining() 计算出异常时长。
        this.globalResetAt = Math.max(0L, globalResetAt);
    }

    /** 简短坐标文本，用于消息 */
    public String shortText() {
        return world + " " + x + ", " + y + ", " + z;
    }

    /**
     * 表名绑定快照。
     * 一次 setTable 只替换一个引用，Folia 不同区域线程不会读到半更新状态。
     */
    private static final class TableBinding {
        private final String table;
        private final java.util.List<String> names;

        private TableBinding(String table, java.util.List<String> names) {
            this.table = table;
            this.names = names;
        }

        private static TableBinding of(String table) {
            if (table == null) {
                // 空绑定必须用空串而不是 null：点位可能来自被删表的旧 points.yml，
                // 后续 getTable()/getPrimaryTable() 的调用方不应再逐个判空。
                return new TableBinding("", java.util.Collections.<String>emptyList());
            }
            if (table.length() > MAX_TABLE_SPEC_LENGTH) {
                // 超长逗号串不能进入 split：即使最终超过 16 张表会被拒绝，
                // 也不应该先为恶意/手误配置分配大量临时字符串。
                return new TableBinding("", java.util.Collections.<String>emptyList());
            }
            // 单表是绝大多数点位：直接复用不可变单元素列表，省掉 ArrayList 与拆分开销。
            if (table.indexOf(',') < 0) {
                String single = table.trim();
                if (single.length() > 64) {
                    single = "";
                }
                return new TableBinding(single, single.isEmpty()
                        ? java.util.Collections.<String>emptyList()
                        : java.util.Collections.singletonList(single));
            }
            java.util.List<String> names = new java.util.ArrayList<String>(2);
            java.util.Set<String> seen = new java.util.HashSet<String>();
            for (String part : table.split(",")) {
                String name = part.trim();
                if (name.isEmpty() || name.length() > 64
                        || !seen.add(name.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                if (names.size() >= MAX_TABLES) {
                    // 超限时不能悄悄丢掉第 17 张表：那会让管理员以为配置已生效，
                    // 实际却少了奖励。整条绑定判为无效，由调用方明确拒绝并告警。
                    return new TableBinding("", java.util.Collections.<String>emptyList());
                }
                names.add(name);
            }
            String canonical = names.isEmpty() ? "" : String.join(",", names);
            return new TableBinding(canonical, names.isEmpty()
                    ? java.util.Collections.<String>emptyList()
                    : java.util.Collections.unmodifiableList(names));
        }
    }
}
