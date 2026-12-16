package com.xrsearch.testsupport;

import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 测试用手动调度器：记录所有任务，由测试显式触发，不创建真实线程。
 * 只实现插件实际会调用的调度入口，其余方法返回类型默认值。
 */
public final class FakeScheduler {

    /** 已提交的任务快照。 */
    public static final class Task {
        public final int id;
        public final Runnable runnable;
        public final long delay;
        public final long period;
        public final boolean async;
        public volatile boolean cancelled;

        Task(int id, Runnable runnable, long delay, long period, boolean async) {
            this.id = id;
            this.runnable = runnable;
            this.delay = delay;
            this.period = period;
            this.async = async;
        }

        public void run() {
            if (!cancelled && runnable != null) {
                runnable.run();
            }
        }
    }

    private final AtomicInteger nextId = new AtomicInteger(1);
    private final List<Task> tasks = Collections.synchronizedList(new ArrayList<Task>());

    public Object proxy() {
        return Proxy.newProxyInstance(FakeScheduler.class.getClassLoader(),
                new Class<?>[]{BukkitScheduler.class}, new Handler());
    }

    public List<Task> tasks() {
        return new ArrayList<Task>(tasks);
    }

    public Task lastAsync() {
        synchronized (tasks) {
            for (int i = tasks.size() - 1; i >= 0; i--) {
                if (tasks.get(i).async) {
                    return tasks.get(i);
                }
            }
        }
        return null;
    }

    public Task lastSync() {
        synchronized (tasks) {
            for (int i = tasks.size() - 1; i >= 0; i--) {
                if (!tasks.get(i).async) {
                    return tasks.get(i);
                }
            }
        }
        return null;
    }

    /** 依次执行当前所有未取消的即时/延迟/循环任务各一次。 */
    public void runAllOnce() {
        List<Task> snapshot = tasks();
        for (Task task : snapshot) {
            task.run();
        }
    }

    public void clear() {
        tasks.clear();
    }

    private Task add(Runnable runnable, long delay, long period, boolean async) {
        Task task = new Task(nextId.getAndIncrement(), runnable, delay, period, async);
        tasks.add(task);
        return task;
    }

    private Object handle(String name, Object[] args) {
        if (name.startsWith("runTask") || name.startsWith("scheduleSync")) {
            Runnable runnable = null;
            long delay = 0L;
            long period = -1L;
            boolean async = name.contains("Async") || name.startsWith("scheduleAsync");
            if (args != null) {
                for (Object arg : args) {
                    if (arg instanceof Runnable) {
                        runnable = (Runnable) arg;
                    } else if (arg instanceof Long) {
                        long value = ((Long) arg).longValue();
                        if (period < 0 && delay == 0L) {
                            delay = value;
                        } else if (period < 0) {
                            period = value;
                        }
                    }
                }
            }
            if (name.contains("Timer")) {
                // runTaskTimer(plugin, runnable, delay, period) / scheduleSyncRepeatingTask(plugin, runnable, delay, period)
                delay = numberArg(args, 2, 0L);
                period = numberArg(args, 3, 1L);
            }
            final Task task = add(runnable, delay, period, async);
            return taskProxy(task);
        }
        if ("cancelTask".equals(name) || "cancelTasks".equals(name)) {
            for (Task task : tasks()) {
                task.cancelled = true;
            }
            return null;
        }
        if ("isQueued".equals(name) || "isCurrentlyRunning".equals(name)) {
            return Boolean.FALSE;
        }
        return defaultValue(getReturnTypePlaceholder(name));
    }

    private static long numberArg(Object[] args, int index, long fallback) {
        if (args != null && index < args.length && args[index] instanceof Number) {
            return ((Number) args[index]).longValue();
        }
        return fallback;
    }

    private static Class<?> getReturnTypePlaceholder(String name) {
        return Void.class;
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class || type == Boolean.class) return Boolean.FALSE;
        if (type == int.class || type == Integer.class) return Integer.valueOf(0);
        if (type == long.class || type == Long.class) return Long.valueOf(0L);
        if (type == List.class) return Collections.emptyList();
        return null;
    }

    private Object taskProxy(final Task task) {
        return Proxy.newProxyInstance(FakeScheduler.class.getClassLoader(),
                new Class<?>[]{BukkitTask.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("cancel".equals(name)) {
                            task.cancelled = true;
                            return null;
                        }
                        if ("isCancelled".equals(name)) return Boolean.valueOf(task.cancelled);
                        if ("getTaskId".equals(name)) return Integer.valueOf(task.id);
                        if ("isSync".equals(name)) return Boolean.valueOf(!task.async);
                        if ("getOwner".equals(name)) return null;
                        if ("hashCode".equals(name)) return Integer.valueOf(task.id);
                        if ("equals".equals(name)) return Boolean.valueOf(proxy == args[0]);
                        if ("toString".equals(name)) return "FakeTask#" + task.id;
                        return defaultValue(method.getReturnType());
                    }
                });
    }

    private final class Handler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            try {
                return handle(method.getName(), args);
            } catch (Throwable failure) {
                throw new RuntimeException("FakeScheduler 处理失败: " + method.getName(), failure);
            }
        }
    }
}