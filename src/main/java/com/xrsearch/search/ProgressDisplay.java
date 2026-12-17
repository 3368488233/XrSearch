package com.xrsearch.search;

import com.xrsearch.compat.Compat;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.util.Text;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.lang.reflect.Array;
import java.lang.reflect.Method;

/**
 * 搜刮进度显示。
 * <p>
 * 支持三种样式：
 * <ul>
 *   <li>BOSSBAR：1.9+ 的 Boss 血条，最直观</li>
 *   <li>ACTIONBAR：动作栏文字</li>
 *   <li>XP：经验条（1.8 的兜底方案）</li>
 * </ul>
 * 低版本没有 BossBar 时会自动降级成经验条，不会报错。
 */
public final class ProgressDisplay {

    private final Player player;
    private String type;
    private final SettingsSnapshot settings;
    /** 进度条固定片段只在这里转换一次，每次刷新不再重复走颜色解析 */
    private final String barPrefix;
    private final String barSuffix;
    private final String barFilledColor;
    private final String barEmptyColor;

    private Object bossBar;
    private boolean xpSaved = false;
    private static Class<?> bossBarClass;
    private static Method bossBarSetProgress;
    private static Method bossBarSetTitle;
    private static Method bossBarRemoveAll;
    private static Method bossBarSetVisible;
    private static Method bossBarShow;
    private static Method bossBarAddPlayer;
    private static volatile boolean bossBarMethodsResolved = false;
    /** BossBar 工厂只解析一次：避免每个会话都做一遍类加载、枚举查找和方法查找。 */
    private static volatile BossBarFactory bossBarFactory;
    private static volatile boolean bossBarFactoryResolved = false;
    private static volatile boolean bossBarFailureLogged = false;
    /** 原版经验公式最多到 21863 级；预计算后每次更新 O(log n)，不再逐级循环。 */
    private static final int MAX_LEVEL = 21863;
    private static final long[] LEVEL_START_XP = new long[MAX_LEVEL + 1];

    static {
        long total = 0L;
        for (int level = 0; level < MAX_LEVEL; level++) {
            LEVEL_START_XP[level] = total;
            total += xpForLevel(level);
        }
        LEVEL_START_XP[MAX_LEVEL] = total;
    }
    private int oldLevel = 0;
    private float oldExp = 0.0F;
    private int oldTotalExperience = 0;
    /** 经验条显示期间玩家实际获得的经验；关闭时不能连同显示一起清掉 */
    private int earnedExperience = 0;
    private int lastDisplayTotal = 0;

    public ProgressDisplay(Player player, SettingsSnapshot settings) {
        this.player = player;
        this.settings = settings;
        this.barPrefix = Text.color("&7[");
        this.barSuffix = Text.color("&7]");
        this.barFilledColor = Text.color(settings.barFilledColor);
        this.barEmptyColor = Text.color(settings.barEmptyColor);
        String configured = settings.progressDisplay;
        if ("BOSSBAR".equals(configured) && !Compat.hasBossBar()) {
            configured = "XP";
        }
        this.type = configured;
        if ("BOSSBAR".equals(type)) {
            createBossBar();
            if (bossBar == null) {
                // 现代服务端如果 BossBar 创建失败，动作栏一定可见；
                // 不要退到经验条去改玩家数据，避免影响玩家原有等级。
                type = Compat.hasBossBar() ? "ACTIONBAR" : "XP";
                if ("XP".equals(type)) {
                    saveXp();
                }
            }
        } else if ("XP".equals(type)) {
            saveXp();
        }
    }

    /** 创建 BossBar（反射，兼容 1.9 - 26.x） */
    private void createBossBar() {
        BossBarFactory factory = resolveBossBarFactory();
        if (factory == null) {
            return;
        }
        // 方法只解析一次；创建每个会话时不再做 Class.forName/getMethod。
        resolveBossBarMethods();
        if (bossBarClass == null || bossBarAddPlayer == null) {
            return;
        }
        try {
            bossBar = factory.create();
            if (bossBar == null) {
                return;
            }
            // 某些服务端创建后默认隐藏，显式 show + setVisible 双保险。
            if (bossBarSetVisible != null) {
                try {
                    bossBarSetVisible.invoke(bossBar, Boolean.TRUE);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:114", t);
                    // 低版本没有 setVisible 时忽略
                }
            }
            if (bossBarShow != null) {
                try {
                    bossBarShow.invoke(bossBar);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:121", t);
                    // 低版本没有 show 时忽略
                }
            }
            bossBarAddPlayer.invoke(bossBar, player);
        } catch (Throwable exception) {
            bossBar = null;
            logBossBarFailure(exception);
        }
    }

    /**
     * 解析并缓存 BossBar 工厂。
     * <p>
     * 1.9+ 的真实签名是 createBossBar(String, BarColor, BarStyle, BarFlag...)；
     * 反射时必须传 BarFlag[]，不能只传前三个参数。旧代码每个会话都查找一次方法，
     * 在 26.4 上还因为漏了 BarFlag[] 静默失败，玩家看不到任何进度。
     */
    private static BossBarFactory resolveBossBarFactory() {
        if (bossBarFactoryResolved) {
            return bossBarFactory;
        }
        synchronized (ProgressDisplay.class) {
            if (bossBarFactoryResolved) {
                return bossBarFactory;
            }
            try {
                Class<?> barColorClass = Class.forName("org.bukkit.boss.BarColor");
                Class<?> barStyleClass = Class.forName("org.bukkit.boss.BarStyle");
                Class<?> barFlagClass = Class.forName("org.bukkit.boss.BarFlag");
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object color = Enum.valueOf((Class<Enum>) barColorClass, "GREEN");
                @SuppressWarnings({"unchecked", "rawtypes"})
                Object style = Enum.valueOf((Class<Enum>) barStyleClass, "SOLID");
                Class<?> flagArrayClass = Array.newInstance(barFlagClass, 0).getClass();
                Object flags = Array.newInstance(barFlagClass, 0);
                Method create;
                try {
                    create = Bukkit.class.getMethod("createBossBar",
                            String.class, barColorClass, barStyleClass, flagArrayClass);
                } catch (NoSuchMethodException ignored) {
                    // 极少数混合端只提供三参数重载。
                    create = Bukkit.class.getMethod("createBossBar",
                            String.class, barColorClass, barStyleClass);
                    flags = null;
                }
                bossBarFactory = new BossBarFactory(create, color, style, flags);
            } catch (Throwable exception) {
                bossBarFactory = null;
                logBossBarFailure(exception);
            }
            bossBarFactoryResolved = true;
            return bossBarFactory;
        }
    }

    /** BossBar 不可用时只提示一次，避免每个玩家开箱都刷屏；同时保留动作栏降级。 */
    private static void logBossBarFailure(Throwable exception) {
        if (bossBarFailureLogged) {
            return;
        }
        bossBarFailureLogged = true;
        try {
            Bukkit.getLogger().warning("[XrSearch] BossBar 创建失败，已自动降级为动作栏显示: "
                    + (exception == null ? "未知原因" : exception.toString()));
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:186", t);
            // 控制台不可用时不能影响搜刮
        }
    }

    /** 已解析好的 BossBar 创建器；flags 为 null 表示服务端只有三参数重载。 */
    private static final class BossBarFactory {
        private final Method create;
        private final Object color;
        private final Object style;
        private final Object flags;

        private BossBarFactory(Method create, Object color, Object style, Object flags) {
            this.create = create;
            this.color = color;
            this.style = style;
            this.flags = flags;
        }

        private Object create() throws Exception {
            Object title = Text.color("&a搜索中");
            if (flags == null) {
                return create.invoke(null, title, color, style);
            }
            return create.invoke(null, title, color, style, flags);
        }
    }

    private void saveXp() {
        try {
            oldLevel = player.getLevel();
            oldExp = player.getExp();
            // 不能直接用 getTotalExperience()：1.8 的 /xp 等命令只改等级/进度，
            // 总经验字段可能仍是 0，直接恢复会把玩家从 105 级打回 1 级。
            // 以玩家当前可见的等级/进度按原版公式反算，才是客户端真实显示的经验。
            oldTotalExperience = totalExperience(oldLevel, oldExp);
            lastDisplayTotal = oldTotalExperience;
            earnedExperience = 0;
            xpSaved = true;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:225", t);
            xpSaved = false;
        }
    }

    /** 更新进度，progress 取值 0.0 - 1.0 */
    public void update(double progress, String text) {
        double clamped = Math.max(0.0D, Math.min(1.0D, progress));
        try {
            if ("BOSSBAR".equals(type) && bossBar != null) {
                resolveBossBarMethods();
                if (bossBarSetProgress != null) {
                    bossBarSetProgress.invoke(bossBar, clamped);
                }
                if (bossBarSetTitle != null) {
                    bossBarSetTitle.invoke(bossBar, text);
                }
                return;
            }
            if ("XP".equals(type)) {
                if (!xpSaved) {
                    // 保存原始经验失败时绝不能继续改玩家经验条，否则关闭时无法恢复；
                    // 退化为动作栏提示，至少不破坏玩家数据。
                    Compat.sendActionBar(player, text);
                    return;
                }
                // 记录“显示值”和玩家当前真实经验之间的差额。
                // 玩家在搜刮过程中获得经验时，下一次 update 不能把它覆盖掉。
                int current = totalExperience(player.getLevel(), player.getExp());
                earnedExperience += current - lastDisplayTotal;
                int displayLevel = (int) Math.round(clamped * 100.0D);
                float displayExp = (float) Math.min(0.999D, clamped);
                player.setLevel(displayLevel);
                player.setExp(displayExp);
                if (xpSaved) {
                    lastDisplayTotal = totalExperience(displayLevel, displayExp);
                }
                return;
            }
            if ("ACTIONBAR".equals(type)) {
                Compat.sendActionBar(player, text);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:267", t);
            // 显示失败不影响搜刮流程
        }
    }

    /**
     * 立即清空动作栏。
     * 动作栏文本由客户端保留约 2–3 秒；取消搜索时如果只停止更新，最后一帧
     * “搜索中 xx%”会残留到自然淡出，看起来像进度条没有关闭。发送空文本可立刻清除。
     */
    public void clearActionBarNow() {
        if ("ACTIONBAR".equals(type)) {
            // 不能发空串：部分 Paper 版本会直接忽略空消息，最后一帧仍留在客户端。
            // 单个空格是可见但无内容的替换帧，能可靠覆盖旧文本。
            Compat.sendActionBar(player, " ");
        }
    }

    /** 关闭并恢复原状 */
    public void close() {
        if (bossBar != null) {
            try {
                resolveBossBarMethods();
                // 先隐藏再移除：少数混合端 removeAll() 的客户端包会晚一帧，
                // 取消搜索后立刻截图/切界面时可能残留一瞬。setVisible(false) 是
                // 客户端立即生效的字段，双保险且只在关闭时多一次反射调用。
                if (bossBarSetVisible != null) {
                    bossBarSetVisible.invoke(bossBar, Boolean.FALSE);
                }
                if (bossBarRemoveAll != null) {
                    bossBarRemoveAll.invoke(bossBar);
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:299", t);
                // 忽略
            }
            bossBar = null;
        }
        if (xpSaved) {
            try {
                // 先计入最后一次 update 之后玩家获得的经验，再恢复“原总经验 + 期间所得”。
                int current = totalExperience(player.getLevel(), player.getExp());
                earnedExperience += current - lastDisplayTotal;
                long restored = Math.max(0L, (long) oldTotalExperience + (long) earnedExperience);
                int restore = (int) Math.min(Integer.MAX_VALUE, restored);
                // setTotalExperience 在 1.8 上只改总经验字段，不会同步客户端等级/进度条；
                // 必须再按总经验反算等级与进度并 setLevel/setExp，玩家界面才会真正恢复。
                int targetLevel = levelAtTotal(restore);
                float targetExp = expAtTotal(restore);
                player.setTotalExperience(restore);
                player.setLevel(targetLevel);
                player.setExp(targetExp);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:318", t);
                // 经验恢复失败时尽量回到原等级，至少不把玩家的经验条留在 100 级。
                try {
                    player.setLevel(oldLevel);
                    player.setExp(oldExp);
                } catch (Throwable t2) {
                    // 忽略
                }
            }
            xpSaved = false;
        }
    }

    private static void resolveBossBarMethods() {
        if (bossBarMethodsResolved) {
            return;
        }
        synchronized (ProgressDisplay.class) {
            if (bossBarMethodsResolved) {
                return;
            }
            try {
                bossBarClass = Class.forName("org.bukkit.boss.BossBar");
                bossBarSetProgress = bossBarClass.getMethod("setProgress", double.class);
                bossBarSetTitle = bossBarClass.getMethod("setTitle", String.class);
                bossBarRemoveAll = bossBarClass.getMethod("removeAll");
                try {
                    bossBarSetVisible = bossBarClass.getMethod("setVisible", boolean.class);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:346", t);
                    bossBarSetVisible = null;
                }
                try {
                    bossBarShow = bossBarClass.getMethod("show");
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:351", t);
                    bossBarShow = null;
                }
                bossBarAddPlayer = bossBarClass.getMethod("addPlayer", Player.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/search/ProgressDisplay.java:355", t);
                bossBarClass = null;
                bossBarSetProgress = null;
                bossBarSetTitle = null;
                bossBarRemoveAll = null;
                bossBarSetVisible = null;
                bossBarShow = null;
                bossBarAddPlayer = null;
            }
            bossBarMethodsResolved = true;
        }
    }

    /** 原版经验公式：当前等级起点总经验 + 当前等级内进度经验（预计算表，O(1)） */
    private static int totalExperience(int level, float exp) {
        int safeLevel = Math.max(0, Math.min(MAX_LEVEL, level));
        long total = LEVEL_START_XP[safeLevel];
        double progress = Math.max(0.0D, Math.min(1.0D, exp));
        total += Math.round(progress * xpForLevel(safeLevel));
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private static int xpForLevel(int level) {
        if (level >= 30) {
            return 112 + (level - 30) * 9;
        }
        if (level >= 15) {
            return 37 + (level - 15) * 5;
        }
        return 7 + level * 2;
    }

    /** 按原版公式反算总经验对应的等级（二分查找，O(log n)）。 */
    private static int levelAtTotal(int total) {
        long remaining = Math.max(0, total);
        int low = 0;
        int high = MAX_LEVEL;
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (LEVEL_START_XP[mid] <= remaining) {
                low = mid;
            } else {
                high = mid - 1;
            }
        }
        return low;
    }

    /** 按原版公式反算总经验在当前等级内的进度。 */
    private static float expAtTotal(int total) {
        long remaining = Math.max(0, total);
        int level = levelAtTotal(total);
        long start = LEVEL_START_XP[level];
        long need = xpForLevel(level);
        long within = Math.max(0L, remaining - start);
        return Math.max(0.0F, Math.min(0.999F, (float) within / (float) need));
    }

    /** 进度条文本 */
    public String barText(double progress) {
        return barPrefix + Text.barColored(progress, settings.barLength, settings.barSymbol,
                barFilledColor, barEmptyColor) + barSuffix;
    }

    /**
     * 完成时是否应保留在屏幕上。
     * BossBar 不占用玩家经验数据，可以在“搜索完成”后继续显示 100%，
     * 直到界面真正关闭；XP 必须先恢复玩家经验，动作栏则会自然淡出。
     */
    public boolean keepsCompletionVisible() {
        return "BOSSBAR".equals(type) && bossBar != null;
    }
}
