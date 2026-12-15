package com.xrsearch.compat;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.Method;

/**
 * 调度器兼容层。
 * <p>
 * Bukkit/Spigot/Paper 使用经典的 BukkitScheduler；
 * Folia 使用区域化调度器（GlobalRegionScheduler / RegionScheduler）。
 * 插件内部统一调用这里的方法，从而同时支持两种服务端。
 */
public final class Scheduler {

    private static Plugin plugin;
    private static boolean folia;
    private static Object globalScheduler;
    private static Method globalRun;
    private static Method globalRunDelayed;
    private static Method globalRunAtFixedRate;
    private static Object asyncScheduler;
    private static Method asyncRunNow;
    private static Method ownedByCurrentRegionMethod;
    /** Folia 下会被多个区域线程同时访问，必须 volatile 才能安全发布。 */
    private static volatile boolean ownedByCurrentRegionResolved;
    /** 只保护首次解析；解析完成后热路径只读 volatile 标志，不再进入监视器。 */
    private static final Object OWNED_REGION_LOCK = new Object();
    /** Folia 区域调度器：按方块坐标投递任务，供 /xrs spill 等无玩家来源使用。 */
    private static Object regionScheduler;
    private static Method regionRun;
    private static Method regionRunDelayed;
    /** Folia 玩家实体调度器；玩家相关任务必须回到玩家所在区域线程。 */
    private static Method entityGetScheduler;
    private static Method entityRun;
    private static Method entityRunDelayed;
    private static Method entityRunAtFixedRate;
    private static volatile boolean entityResolved;
    /** 只保护首次解析；解析完成后热路径只读 volatile 标志，不再进入监视器。 */
    private static final Object ENTITY_SCHEDULER_LOCK = new Object();
    /** Folia ScheduledTask 的公共接口方法；实现类可能是包私有，必须通过接口反射调用。 */
    private static Method foliaTaskCancel;
    private static Method foliaTaskIsCancelled;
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
        ownedByCurrentRegionMethod = null;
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

            globalRun = schedulerClass.getMethod("run", pluginClass, consumerClass);
            globalRunDelayed = schedulerClass.getMethod("runDelayed", pluginClass, consumerClass, long.class);
            globalRunAtFixedRate = schedulerClass.getMethod("runAtFixedRate", pluginClass, consumerClass, long.class, long.class);
            try {
                Class<?> scheduledTaskClass = Class.forName(
                        "io.papermc.paper.threadedregions.scheduler.ScheduledTask");
                foliaTaskCancel = scheduledTaskClass.getMethod("cancel");
                foliaTaskIsCancelled = scheduledTaskClass.getMethod("isCancelled");
            } catch (Throwable ignored) {
                // 老版本 Folia 没有公共 ScheduledTask 接口时退回实现类反射
                foliaTaskCancel = null;
                foliaTaskIsCancelled = null;
            }
            try {
                entityGetScheduler = org.bukkit.entity.Entity.class.getMethod("getScheduler");
                Class<?> entitySchedulerClass = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                entityRun = entitySchedulerClass.getMethod("run", pluginClass, consumerClass, Runnable.class);
                entityRunDelayed = entitySchedulerClass.getMethod("runDelayed", pluginClass, consumerClass, Runnable.class, long.class);
                entityRunAtFixedRate = entitySchedulerClass.getMethod("runAtFixedRate", pluginClass, consumerClass, Runnable.class, long.class, long.class);
            } catch (Throwable ignored) {
                // 老 Folia 或探测失败时退回全局调度；玩家任务仍会执行，只是不在区域线程
                entityGetScheduler = null;
                entityRun = null;
                entityRunDelayed = null;
                entityRunAtFixedRate = null;
            }
            entityResolved = true;
            try {
                Object region = Bukkit.getServer().getClass().getMethod("getRegionScheduler").invoke(Bukkit.getServer());
                Class<?> regionClass = Class.forName("io.papermc.paper.threadedregions.scheduler.RegionScheduler");
                Class<?> locationClass = Class.forName("org.bukkit.Location");
                regionRun = regionClass.getMethod("run", pluginClass, locationClass, consumerClass);
                regionRunDelayed = regionClass.getMethod("runDelayed", pluginClass, locationClass,
                        consumerClass, long.class);
                regionScheduler = region;
            } catch (Throwable ignored) {
                regionScheduler = null;
                regionRun = null;
                regionRunDelayed = null;
            }
            try {
                Object async = Bukkit.getServer().getClass().getMethod("getAsyncScheduler").invoke(Bukkit.getServer());
                Class<?> asyncClass = Class.forName("io.papermc.paper.threadedregions.scheduler.AsyncScheduler");
                asyncRunNow = asyncClass.getMethod("runNow", pluginClass, consumerClass);
                asyncScheduler = async;
            } catch (Throwable ignored) {
                // 异步调度器探测失败不影响区域/全局调度
                asyncRunNow = null;
                asyncScheduler = null;
            }
        } catch (Throwable ignored) {
            // 探测失败时退回 Bukkit 调度器
            folia = false;
        }
    }

    /** 立即在主线程执行 */
    public static TaskHandle run(Runnable task) {
        if (folia) {
            try {
                java.util.function.Consumer<Object> consumer = new java.util.function.Consumer<Object>() {
                    @Override
                    public void accept(Object ignored) {
                        task.run();
                    }
                };
                Object handle = globalRun.invoke(globalScheduler, plugin, consumer);
                return new TaskHandle(handle, true);
            } catch (Throwable ignored) {
                // 降级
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
                regionRunDelayed.invoke(regionScheduler, plugin, location, consumer(task),
                        Math.max(0L, delayTicks));
                return true;
            } catch (Throwable ignored) {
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
                java.util.function.Consumer<Object> consumer = new java.util.function.Consumer<Object>() {
                    @Override
                    public void accept(Object ignored) {
                        task.run();
                    }
                };
                Object handle = globalRunDelayed.invoke(globalScheduler, plugin, consumer, delay);
                return new TaskHandle(handle, true);
            } catch (Throwable ignored) {
                // 降级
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
                java.util.function.Consumer<Object> consumer = new java.util.function.Consumer<Object>() {
                    @Override
                    public void accept(Object ignored) {
                        task.run();
                    }
                };
                Object handle = globalRunAtFixedRate.invoke(globalScheduler, plugin, consumer, delay, period);
                return new TaskHandle(handle, true);
            } catch (Throwable ignored) {
                // 降级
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
        if (ownedByCurrentRegionMethod == null) {
            return false;
        }
        try {
            Object result = ownedByCurrentRegionMethod.invoke(null, player);
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable ignored) {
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
                ownedByCurrentRegionMethod = Bukkit.class.getMethod(
                        "isOwnedByCurrentRegion", org.bukkit.entity.Entity.class);
            } catch (Throwable ignored) {
                ownedByCurrentRegionMethod = null;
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
            if (entityRun == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = entityGetScheduler.invoke(player);
                if (scheduler != null) {
                    Object handle = entityRun.invoke(scheduler, plugin, consumer(task), NOOP);
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable ignored) {
                // 玩家已退出/区域已销毁时不能退回全局线程操作玩家对象。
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
            if (entityRunDelayed == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = entityGetScheduler.invoke(player);
                if (scheduler != null) {
                    Object handle = entityRunDelayed.invoke(scheduler, plugin, consumer(task), NOOP,
                            Math.max(0L, delayTicks));
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable ignored) {
                // 玩家已退出/区域已销毁时忽略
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
            if (entityRunAtFixedRate == null) {
                return new TaskHandle(null, true);
            }
            try {
                Object scheduler = entityGetScheduler.invoke(player);
                if (scheduler != null) {
                    Object handle = entityRunAtFixedRate.invoke(scheduler, plugin, consumer(task), NOOP,
                            Math.max(0L, delayTicks), Math.max(1L, periodTicks));
                    if (handle != null) {
                        return new TaskHandle(handle, true);
                    }
                }
            } catch (Throwable ignored) {
                // 玩家已退出/区域已销毁时忽略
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
                entityGetScheduler = org.bukkit.entity.Entity.class.getMethod("getScheduler");
                Class<?> entitySchedulerClass = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                Class<?> consumerClass = Class.forName("java.util.function.Consumer");
                Class<?> pluginClass = Class.forName("org.bukkit.plugin.Plugin");
                entityRun = entitySchedulerClass.getMethod("run", pluginClass, consumerClass, Runnable.class);
                entityRunDelayed = entitySchedulerClass.getMethod("runDelayed", pluginClass, consumerClass, Runnable.class, long.class);
                entityRunAtFixedRate = entitySchedulerClass.getMethod("runAtFixedRate", pluginClass, consumerClass, Runnable.class, long.class, long.class);
            } catch (Throwable ignored) {
                entityGetScheduler = null;
                entityRun = null;
                entityRunDelayed = null;
                entityRunAtFixedRate = null;
            }
            // 标志位最后置位：其他区域线程看到 true 时，上面四个字段一定已经写完。
            entityResolved = true;
        }
    }

    private static java.util.function.Consumer<Object> consumer(final Runnable task) {
        return new java.util.function.Consumer<Object>() {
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
                regionRun.invoke(regionScheduler, plugin, location, consumer(task));
                return true;
            } catch (Throwable ignored) {
                // 区域调度失败时不要退回全局线程操作方块。
            }
        }
        return false;
    }

    /** 异步执行；Folia 使用 AsyncScheduler，其他服务端使用 Bukkit 异步任务。 */
    public static void runAsync(Runnable task) {
        if (task == null) {
            return;
        }
        if (folia && asyncRunNow != null && asyncScheduler != null) {
            try {
                java.util.function.Consumer<Object> consumer = new java.util.function.Consumer<Object>() {
                    @Override
                    public void accept(Object ignored) {
                        task.run();
                    }
                };
                asyncRunNow.invoke(asyncScheduler, plugin, consumer);
                return;
            } catch (Throwable ignored) {
                // 降级
            }
            // Folia 的 AsyncScheduler 不可用时不能调用 Bukkit 异步调度器；
            // 数据写入不能在无提示的情况下丢失，退回当前线程执行（写入本身是原子的）。
            task.run();
            return;
        }
        Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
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
                        foliaTaskCancel.invoke(handle);
                    } else {
                        Method method = handle.getClass().getMethod("cancel");
                        method.invoke(handle);
                    }
                } else {
                    ((BukkitTask) handle).cancel();
                    cancelled = true;
                }
            } catch (Throwable ignored) {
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
                        Object result = foliaTaskIsCancelled.invoke(handle);
                        return result instanceof Boolean && (Boolean) result;
                    }
                    Method method = handle.getClass().getMethod("isCancelled");
                    Object result = method.invoke(handle);
                    return result instanceof Boolean && (Boolean) result;
                }
                // 1.8 BukkitTask 没有 isCancelled()，由句柄自己记录取消状态。
                return cancelled;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }
}
