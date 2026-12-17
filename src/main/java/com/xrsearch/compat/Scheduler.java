package com.xrsearch.compat;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * 调度器兼容层。
 * <p>
 * Bukkit/Spigot/Paper 使用经典的 BukkitScheduler；
 * Folia 使用区域化调度器（GlobalRegionScheduler / RegionScheduler / EntityScheduler）。
 * 插件内部统一调用这里的方法，从而同时支持两种服务端。
 * <p>
 * Folia 分支全部使用启动时缓存好的 {@link MethodHandle}，签名通过
 * {@link MethodType#asType} 归一为 {@code (Object, Plugin, Consumer, ...)}，
 * 热路径用 {@code invokeExact} 直接调用，避免 {@code Method.invoke} 的反射参数
 * 数组与访问检查开销。
 */
public final class Scheduler {

    private static Plugin plugin;
    private static boolean folia;
    private static Object globalScheduler;
    private static MethodHandle globalRun;
    private static MethodHandle globalRunDelayed;
    private static MethodHandle globalRunAtFixedRate;
    private static Object asyncScheduler;
    private static MethodHandle asyncRunNow;
    private static MethodHandle asyncRunDelayed;
    private static MethodHandle asyncRunAtFixedRate;
    /** 精确签名 {@code boolean isOwnedByCurrentRegion(Entity)}，玩家交互热路径直接 invokeExact。 */
    private static MethodHandle ownedByCurrentRegion;
    /** Folia 下会被多个区域线程同时访问，必须 volatile 才能安全发布。 */
    private static volatile boolean ownedByCurrentRegionResolved;
    /** Folia 全局 tick 线程判断；重载等跨线程等待前必须避开全局线程，避免看门狗。 */
    private static MethodHandle globalTickThread;
    private static volatile boolean globalTickThreadResolved;
    /** 只保护首次解析；解析完成后热路径只读 volatile 标志，不再进入监视器。 */
    private static final Object OWNED_REGION_LOCK = new Object();
    /** Folia 区域调度器：按方块坐标投递任务，供 /xrs spill 等无玩家来源使用。 */
    private static Object regionScheduler;
    private static MethodHandle regionRun;
    private static MethodHandle regionRunDelayed;
    /** Folia 玩家实体调度器；玩家相关任务必须回到玩家所在区域线程。 */
    private static MethodHandle entityGetScheduler;
    private static MethodHandle entityRun;
    private static MethodHandle entityRunDelayed;
    private static MethodHandle entityRunAtFixedRate;
    private static volatile boolean entityResolved;
    /** 只保护首次解析；解析完成后热路径只读 volatile 标志，不再进入监视器。 */
    private static final Object ENTITY_SCHEDULER_LOCK = new Object();
    /** Folia ScheduledTask 的公共接口方法；实现类可能是包私有，必须通过接口调用。 */
    private static MethodHandle foliaTaskCancel;
    private static MethodHandle foliaTaskIsCancelled;
    /** Folia 调度失败日志限流，避免区域线程异常时每 tick 刷屏。 */
    private static volatile long lastFoliaWarningAt = 0L;
    private static final Runnable NOOP = new Runnable() {
        @Override
        public void run() {
            // 玩家已离线/区域已销毁时的 retired 回调
        }
    };

    private Scheduler() {
    }

    /** 插件启动时初始化 */
    public static void init(Plugin owner) {
        plugin = owner;
        folia = Compat.isFolia();
        ownedByCurrentRegionResolved = false;
        if (!folia) {
            return;
        }
        try {
            Method getter = Bukkit.getServer().getClass().getMethod("getGlobalRegionScheduler");
            globalScheduler = getter.invoke(Bukkit.getServer());
            Class<?> schedulerClass = Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler");
            Class<?> consumerClass = Class.forName("java.util.function.Consumer");
            Class<?> pluginClass = Class.forName("org.bukkit.plugin.Plugin");

            globalRun = handle(schedulerClass.getMethod("run", pluginClass, consumerClass),
                    Object.class, Object.class, Plugin.class, Consumer.class);
            globalRunDelayed = handle(schedulerClass.getMethod("runDelayed", pluginClass, consumerClass, long.class),
                    Object.class, Object.class, Plugin.class, Consumer.class, long.class);
            globalRunAtFixedRate = handle(schedulerClass.getMethod("runAtFixedRate", pluginClass, consumerClass,
                            long.class, long.class),
                    Object.class, Object.class, Plugin.class, Consumer.class, long.class, long.class);
            try {
                Class<?> scheduledTaskClass = Class.forName(
                        "io.papermc.paper.threadedregions.scheduler.ScheduledTask");
                foliaTaskCancel = handle(scheduledTaskClass.getMethod("cancel"), void.class, Object.class);
                foliaTaskIsCancelled = handle(scheduledTaskClass.getMethod("isCancelled"),
                        boolean.class, Object.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:105", t);
                // 老版本 Folia 没有公共 ScheduledTask 接口时退回实现类反射
                foliaTaskCancel = null;
                foliaTaskIsCancelled = null;
            }
            try {
                entityGetScheduler = handle(Entity.class.getMethod("getScheduler"), Object.class, Entity.class);
                Class<?> entitySchedulerClass = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                entityRun = handle(entitySchedulerClass.getMethod("run", pluginClass, consumerClass, Runnable.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class);
                entityRunDelayed = handle(entitySchedulerClass.getMethod("runDelayed", pluginClass,
                                consumerClass, Runnable.class, long.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class, long.class);
                entityRunAtFixedRate = handle(entitySchedulerClass.getMethod("runAtFixedRate", pluginClass,
                                consumerClass, Runnable.class, long.class, long.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class,
                        long.class, long.class);
            } catch (Throwable failure) {
                // 玩家任务必须回到实体所属区域线程；拿不到 EntityScheduler 时不能伪装成功。
                plugin.getLogger().log(Level.SEVERE,
                        "Folia EntityScheduler 不可用，玩家搜刮任务无法安全调度。", failure);
                throw new IllegalStateException("Folia EntityScheduler 不可用", failure);
            }
            entityResolved = true;
            try {
                Object region = Bukkit.getServer().getClass().getMethod("getRegionScheduler").invoke(Bukkit.getServer());
                Class<?> regionClass = Class.forName("io.papermc.paper.threadedregions.scheduler.RegionScheduler");
                Class<?> locationClass = Class.forName("org.bukkit.Location");
                regionRun = handle(regionClass.getMethod("run", pluginClass, locationClass, consumerClass),
                        Object.class, Object.class, Plugin.class, Location.class, Consumer.class);
                regionRunDelayed = handle(regionClass.getMethod("runDelayed", pluginClass, locationClass,
                                consumerClass, long.class),
                        Object.class, Object.class, Plugin.class, Location.class, Consumer.class, long.class);
                regionScheduler = region;
            } catch (Throwable failure) {
                // 区域调度用于方块粒子/掉落等可选路径；缺失时对应操作会明确返回 false。
                regionScheduler = null;
                regionRun = null;
                regionRunDelayed = null;
                plugin.getLogger().warning("Folia 区域调度器不可用，方块级效果将跳过: "
                        + safeMessage(failure));
            }
            try {
                Object async = Bukkit.getServer().getClass().getMethod("getAsyncScheduler").invoke(Bukkit.getServer());
                Class<?> asyncClass = Class.forName("io.papermc.paper.threadedregions.scheduler.AsyncScheduler");
                asyncRunNow = handle(asyncClass.getMethod("runNow", pluginClass, consumerClass),
                        void.class, Object.class, Plugin.class, Consumer.class);
                asyncRunDelayed = handle(asyncClass.getMethod("runDelayed", pluginClass, consumerClass,
                                long.class, java.util.concurrent.TimeUnit.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, long.class,
                        java.util.concurrent.TimeUnit.class);
                asyncRunAtFixedRate = handle(asyncClass.getMethod("runAtFixedRate", pluginClass, consumerClass,
                                long.class, long.class, java.util.concurrent.TimeUnit.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, long.class, long.class,
                        java.util.concurrent.TimeUnit.class);
                asyncScheduler = async;
            } catch (Throwable failure) {
                // 异步调度失败时存储会退回调用线程同步写盘，不能调用 Bukkit 异步调度器。
                asyncRunNow = null;
                asyncRunDelayed = null;
                asyncRunAtFixedRate = null;
                asyncScheduler = null;
                plugin.getLogger().warning("Folia 异步调度器不可用，存储写入将同步执行: "
                        + safeMessage(failure));
            }
        } catch (Throwable failure) {
            // Folia 已确认却拿不到调度器时绝不能退回 BukkitScheduler：
            // Folia 没有该调度器，退回只会在第一次任务时抛 UnsupportedOperationException，
            // 甚至把方块/玩家操作留在错误线程。这里明确失败，由 onEnable 回滚并提示管理员。
            plugin.getLogger().log(Level.SEVERE,
                    "Folia 调度器初始化失败，插件无法安全运行；请确认服务端版本与插件兼容。", failure);
            throw new IllegalStateException("Folia 调度器初始化失败", failure);
        }
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty()
                ? failure.getClass().getSimpleName() : message;
    }

    /** Folia 调度失败时记录一次可操作日志，30 秒内不重复刷屏。 */
    private static void warnFoliaFailure(String action, Throwable failure) {
        long now = System.currentTimeMillis();
        if (now - lastFoliaWarningAt < 30000L) {
            return;
        }
        lastFoliaWarningAt = now;
        if (plugin != null) {
            plugin.getLogger().warning("Folia " + action + "失败: " + safeMessage(failure));
        }
    }

    /**
     * 反射方法转成归一化方法句柄。
     * 返回类型统一为 Object/void/boolean，参数中的 Folia 实现类统一放宽为 Object/接口，
     * 这样调用点可以全部使用 invokeExact，不必在每次调用时做 asType。
     */
    private static MethodHandle handle(Method method, Class<?> returnType, Class<?>... parameters) throws Exception {
        method.setAccessible(true);
        return MethodHandles.lookup().unreflect(method)
                .asType(MethodType.methodType(returnType, parameters));
    }

    /** 立即在主线程执行 */
    public static TaskHandle run(Runnable task) {
        if (folia) {
            try {
                Object handle = (Object) globalRun.invokeExact(globalScheduler, plugin, consumer(task));
                return new TaskHandle(handle, true);
            } catch (Throwable failure) {
                warnFoliaFailure("全局立即任务调度", failure);
            }
            // Folia 没有 BukkitScheduler；探测失败时绝不能回退到 Bukkit 调度器，
            // 否则会直接抛 UnsupportedOperationException，把调用方（区域线程）打断。
            return new TaskHandle(null, true);
        }
        BukkitTask bukkitTask = Bukkit.getScheduler().runTask(plugin, task);
        return new TaskHandle(bukkitTask, false);
    }

    /** 在指定位置所属区域线程延迟执行；单位 tick。 */
    public static boolean runLaterAt(Location location, long delayTicks, Runnable task) {
        if (task == null) {
            return false;
        }
        if (!folia) {
            Bukkit.getScheduler().runTaskLater(plugin, task, Math.max(0L, delayTicks));
            return true;
        }
        if (regionRunDelayed != null && regionScheduler != null && location != null
                && location.getWorld() != null) {
            try {
                Object ignored = (Object) regionRunDelayed.invokeExact(regionScheduler, plugin, location,
                        consumer(task), Math.max(0L, delayTicks));
                return true;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:244", t);
                // 位置所属区域已销毁时不要退回全局线程操作方块。
            }
        }
        return false;
    }

    /** 延迟执行（单位：tick） */
    public static TaskHandle runLater(Runnable task, long delayTicks) {
        long delay = Math.max(0L, delayTicks);
        if (folia) {
            try {
                Object handle = (Object) globalRunDelayed.invokeExact(globalScheduler, plugin,
                        consumer(task), delay);
                return new TaskHandle(handle, true);
            } catch (Throwable failure) {
                warnFoliaFailure("全局延迟任务调度", failure);
            }
            // 同 run()：Folia 下不能退回 BukkitScheduler。
            return new TaskHandle(null, true);
        }
        BukkitTask bukkitTask = Bukkit.getScheduler().runTaskLater(plugin, task, delay);
        return new TaskHandle(bukkitTask, false);
    }

    /** 循环执行（单位：tick） */
    public static TaskHandle runTimer(Runnable task, long delayTicks, long periodTicks) {
        long delay = Math.max(0L, delayTicks);
        long period = Math.max(1L, periodTicks);
        if (folia) {
            try {
                Object handle = (Object) globalRunAtFixedRate.invokeExact(globalScheduler, plugin,
                        consumer(task), delay, period);
                return new TaskHandle(handle, true);
            } catch (Throwable failure) {
                warnFoliaFailure("全局循环任务调度", failure);
            }
            // 同 run()：Folia 下不能退回 BukkitScheduler。
            return new TaskHandle(null, true);
        }
        BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimer(plugin, task, delay, period);
        return new TaskHandle(bukkitTask, false);
    }

    /**
     * 当前线程是否已经拥有该玩家的区域。
     * <p>
     * Folia 的玩家命令/事件通常就在该玩家区域线程执行；此时再调用 EntityScheduler.run
     * 会把任务排到“下一 tick”，而调用方如果正持锁等待任务完成就会卡到超时。
     * 使用 Bukkit.isOwnedByCurrentRegion(Entity) 做精确判断；旧版 Folia 没有该 API 时
     * 返回 false，继续走原来的调度路径。
     */
    public static boolean isOwnedByCurrentRegion(Player player) {
        if (!folia || player == null) {
            return false;
        }
        if (!ownedByCurrentRegionResolved) {
            resolveOwnedByCurrentRegion();
        }
        MethodHandle handle = ownedByCurrentRegion;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact((Entity) player);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:309", t);
            return false;
        }
    }

    /**
     * 当前线程是否为 Folia 全局 tick 线程。
     * <p>
     * 全局线程上等待玩家区域任务可能自锁：玩家位于全局区域时，EntityScheduler
     * 会把任务排到当前线程，而当前线程正持 latch 等待，最终触发看门狗。
     * 非 Folia 或旧版无此 API 时返回 false，调用方按普通线程处理。
     */
    public static boolean isGlobalTickThread() {
        if (!folia) {
            return false;
        }
        if (!globalTickThreadResolved) {
            synchronized (OWNED_REGION_LOCK) {
                if (!globalTickThreadResolved) {
                    try {
                        globalTickThread = handle(Bukkit.class.getMethod("isGlobalTickThread"),
                                boolean.class);
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:331", t);
                        globalTickThread = null;
                    }
                    globalTickThreadResolved = true;
                }
            }
        }
        MethodHandle handle = globalTickThread;
        if (handle == null) {
            return false;
        }
        try {
            return (boolean) handle.invokeExact();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:344", t);
            return false;
        }
    }

    /**
     * 单次解析 Bukkit.isOwnedByCurrentRegion(Entity)。
     * <p>
     * Folia 下本方法可能被多个区域线程同时调用：synchronized 保证只解析一次，
     * 标志位在所有字段写完后才置位，避免别的线程看到「已完成但方法为 null」
     * 而误判为非本区域，进而多绕一次实体调度。
     */
    private static void resolveOwnedByCurrentRegion() {
        if (ownedByCurrentRegionResolved) {
            return;
        }
        synchronized (OWNED_REGION_LOCK) {
            if (ownedByCurrentRegionResolved) {
                return;
            }
            try {
                ownedByCurrentRegion = handle(Bukkit.class.getMethod(
                        "isOwnedByCurrentRegion", Entity.class), boolean.class, Entity.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:367", t);
                ownedByCurrentRegion = null;
            }
            ownedByCurrentRegionResolved = true;
        }
    }

    /**
     * 立即在玩家所在区域线程执行。
     * <p>
     * Folia 不允许从全局线程打开玩家背包、改玩家经验条；
     * 非 Folia 或探测失败时退回普通主线程调度。
     */
    public static TaskHandle runFor(Player player, Runnable task) {
        if (folia) {
            if (player == null || task == null) {
                return new TaskHandle(null, true);
            }
            resolveEntityScheduler();
            MethodHandle run = entityRun;
            MethodHandle getScheduler = entityGetScheduler;
            if (run == null || getScheduler == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = (Object) getScheduler.invokeExact((Entity) player);
                if (scheduler != null) {
                    Object handle = (Object) run.invokeExact(scheduler, plugin, consumer(task), NOOP);
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable failure) {
                // 玩家已退出/区域已销毁时不能退回全局线程操作玩家对象。
                warnFoliaFailure("玩家立即任务调度", failure);
            }
            return new TaskHandle(null, true);
        }
        return run(task);
    }

    /** 延迟在玩家所在区域线程执行；单位 tick。 */
    public static TaskHandle runLaterFor(Player player, Runnable task, long delayTicks) {
        if (folia) {
            if (player == null || task == null) {
                return new TaskHandle(null, true);
            }
            resolveEntityScheduler();
            MethodHandle delayed = entityRunDelayed;
            MethodHandle getScheduler = entityGetScheduler;
            if (delayed == null || getScheduler == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = (Object) getScheduler.invokeExact((Entity) player);
                if (scheduler != null) {
                    Object handle = (Object) delayed.invokeExact(scheduler, plugin, consumer(task), NOOP,
                            Math.max(0L, delayTicks));
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable failure) {
                // 玩家已退出/区域已销毁时忽略，但记录一次便于排查区域线程问题。
                warnFoliaFailure("玩家延迟任务调度", failure);
            }
            return new TaskHandle(null, true);
        }
        return runLater(task, delayTicks);
    }

    /** 在玩家所在区域线程循环执行；单位 tick。 */
    public static TaskHandle runTimerFor(Player player, Runnable task, long delayTicks, long periodTicks) {
        if (folia) {
            if (player == null || task == null) {
                return new TaskHandle(null, true);
            }
            resolveEntityScheduler();
            MethodHandle timer = entityRunAtFixedRate;
            MethodHandle getScheduler = entityGetScheduler;
            if (timer == null || getScheduler == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = (Object) getScheduler.invokeExact((Entity) player);
                if (scheduler != null) {
                    Object handle = (Object) timer.invokeExact(scheduler, plugin, consumer(task), NOOP,
                            Math.max(0L, delayTicks), Math.max(1L, periodTicks));
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable failure) {
                // 玩家已退出/区域已销毁时忽略，但记录一次便于排查区域线程问题。
                warnFoliaFailure("玩家循环任务调度", failure);
            }
            return new TaskHandle(null, true);
        }
        return runTimer(task, delayTicks, periodTicks);
    }

    private static void resolveEntityScheduler() {
        if (entityResolved) {
            return;
        }
        synchronized (ENTITY_SCHEDULER_LOCK) {
            if (entityResolved) {
                return;
            }
            if (!folia) {
                entityResolved = true;
                return;
            }
            try {
                entityGetScheduler = handle(Entity.class.getMethod("getScheduler"), Object.class, Entity.class);
                Class<?> entitySchedulerClass = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                Class<?> consumerClass = Class.forName("java.util.function.Consumer");
                Class<?> pluginClass = Class.forName("org.bukkit.plugin.Plugin");
                entityRun = handle(entitySchedulerClass.getMethod("run", pluginClass, consumerClass, Runnable.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class);
                entityRunDelayed = handle(entitySchedulerClass.getMethod("runDelayed", pluginClass,
                                consumerClass, Runnable.class, long.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class, long.class);
                entityRunAtFixedRate = handle(entitySchedulerClass.getMethod("runAtFixedRate", pluginClass,
                                consumerClass, Runnable.class, long.class, long.class),
                        Object.class, Object.class, Plugin.class, Consumer.class, Runnable.class,
                        long.class, long.class);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:494", t);
                entityGetScheduler = null;
                entityRun = null;
                entityRunDelayed = null;
                entityRunAtFixedRate = null;
            }
            // 标志位最后置位：其他区域线程看到 true 时，上面四个字段一定已经写完。
            entityResolved = true;
        }
    }

    private static Consumer<Object> consumer(final Runnable task) {
        return new Consumer<Object>() {
            @Override
            public void accept(Object ignored) {
                task.run();
            }
        };
    }

    /**
     * 在指定方块/位置所属区域线程执行。
     * Folia 的方块读写、掉落物生成必须在该位置所属区域线程；非 Folia 直接同步执行，
     * 避免命令语义从“立即执行”变成“下一 tick 执行”。
     */
    public static boolean runAt(Location location, Runnable task) {
        if (task == null) {
            return false;
        }
        if (!folia) {
            task.run();
            return true;
        }
        if (regionRun != null && regionScheduler != null && location != null
                && location.getWorld() != null) {
            try {
                Object ignored = (Object) regionRun.invokeExact(regionScheduler, plugin, location, consumer(task));
                return true;
            } catch (Throwable failure) {
                // 区域调度失败时不要退回全局线程操作方块。
                warnFoliaFailure("区域任务调度", failure);
            }
        }
        return false;
    }

    /** 异步执行；Folia 使用 AsyncScheduler，其他服务端使用 Bukkit 异步任务。 */
    public static void runAsync(Runnable task) {
        if (task == null) {
            return;
        }
        if (folia) {
            if (asyncRunNow != null && asyncScheduler != null) {
                try {
                    asyncRunNow.invokeExact(asyncScheduler, plugin, consumer(task));
                    return;
                } catch (Throwable failure) {
                    warnFoliaFailure("异步任务调度", failure);
                }
            }
            // Folia 的 AsyncScheduler 不可用时不能调用 Bukkit 异步调度器，更不能退回当前线程
            // （主/区域线程做 IO 会直接卡 tick）。明确抛错让调用方失败关闭/保留重试。
            throw new IllegalStateException("Folia AsyncScheduler 不可用，拒绝在调用线程执行异步任务");
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
    }

    /** 异步延迟执行；延迟单位为毫秒，供存储写合并队列等后台任务使用。 */
    public static void runAsyncLater(Runnable task, long delayMillis) {
        if (task == null) {
            return;
        }
        long delay = Math.max(0L, delayMillis);
        if (folia) {
            if (asyncRunDelayed != null && asyncScheduler != null) {
                try {
                    asyncRunDelayed.invokeExact(asyncScheduler, plugin, consumer(task), delay,
                            java.util.concurrent.TimeUnit.MILLISECONDS);
                    return;
                } catch (Throwable failure) {
                    warnFoliaFailure("异步延迟任务调度", failure);
                }
            }
            throw new IllegalStateException("Folia AsyncScheduler 不可用，拒绝在调用线程执行延迟异步任务");
        }
        long ticks = Math.max(1L, (delay + 49L) / 50L);
        Bukkit.getScheduler().runTaskLaterAsynchronously(plugin, task, ticks);
    }

    /** 异步循环执行；延迟/周期单位为毫秒。 */
    public static TaskHandle runTimerAsync(Runnable task, long delayMillis, long periodMillis) {
        if (task == null) {
            return new TaskHandle(null, true);
        }
        long delay = Math.max(0L, delayMillis);
        long period = Math.max(1L, periodMillis);
        if (folia) {
            if (asyncRunAtFixedRate != null && asyncScheduler != null) {
                try {
                    Object handle = (Object) asyncRunAtFixedRate.invokeExact(asyncScheduler, plugin,
                            consumer(task), delay, period, java.util.concurrent.TimeUnit.MILLISECONDS);
                    return new TaskHandle(handle, true);
                } catch (Throwable failure) {
                    warnFoliaFailure("异步循环任务调度", failure);
                }
            }
            throw new IllegalStateException("Folia AsyncScheduler 不可用，无法启动异步循环任务");
        }
        long delayTicks = Math.max(1L, (delay + 49L) / 50L);
        long periodTicks = Math.max(1L, (period + 49L) / 50L);
        BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimerAsynchronously(
                plugin, task, delayTicks, periodTicks);
        return new TaskHandle(bukkitTask, false);
    }

    /**
     * 任务句柄。
     * 同时包装 BukkitTask 与 Folia 的 ScheduledTask。
     */
    public static final class TaskHandle {

        private final Object handle;
        private final boolean foliaTask;
        private volatile boolean cancelled = false;

        TaskHandle(Object handle, boolean foliaTask) {
            this.handle = handle;
            this.foliaTask = foliaTask;
        }

        /** 是否真的拿到了可取消的任务句柄；Folia 玩家已退出时可能为 false。 */
        public boolean isScheduled() {
            return handle != null;
        }

        /** 取消任务 */
        public void cancel() {
            if (handle == null) {
                return;
            }
            try {
                if (foliaTask) {
                    if (foliaTaskCancel != null) {
                        foliaTaskCancel.invokeExact(handle);
                    } else {
                        Method method = handle.getClass().getMethod("cancel");
                        method.invoke(handle);
                    }
                } else {
                    ((BukkitTask) handle).cancel();
                    cancelled = true;
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:646", t);
                // 忽略
            }
        }

        /** 是否已取消 */
        public boolean isCancelled() {
            if (handle == null) {
                return true;
            }
            try {
                if (foliaTask) {
                    if (foliaTaskIsCancelled != null) {
                        return (boolean) foliaTaskIsCancelled.invokeExact(handle);
                    }
                    Method method = handle.getClass().getMethod("isCancelled");
                    Object result = method.invoke(handle);
                    return result instanceof Boolean && (Boolean) result;
                }
                // 1.8 BukkitTask 没有 isCancelled()，由句柄自己记录取消状态。
                return cancelled;
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/compat/Scheduler.java:667", t);
                return false;
            }
        }
    }
}
