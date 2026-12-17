package com.xrsearch.gui;

import com.xrsearch.XrSearch;
import com.xrsearch.XrSearchContext;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.loot.LootTable;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bukkit.plugin.EventExecutor;

/**
 * 聊天输入管理器。
 * <p>
 * 编辑器里很多值需要玩家手动输入（比如权重、冷却时间），
 * 点击按钮后进入「等待输入」状态，玩家在聊天栏输入内容即可。
 * 输入 cancel 取消。
 */
public class ChatInputManager implements Listener {

    private final XrSearchContext plugin;
    // 聊天事件是异步线程，request/cancel 在主线程；必须使用并发容器，
    // 否则同时输入/退出时可能破坏 HashMap 内部结构。
    private final Map<UUID, PendingInput> waiting = new ConcurrentHashMap<UUID, PendingInput>();

    /** 待处理输入：绑定表名，回调整形前重新校验权限与表是否仍存在。 */
    private static final class PendingInput {
        final LootTable table;
        final Consumer<String> callback;

        PendingInput(LootTable table, Consumer<String> callback) {
            this.table = table;
            this.callback = callback;
        }
    }
    /**
     * 现代 AsyncChatEvent 注册成功后，旧 AsyncPlayerChatEvent 只作为兼容占位，
     * 不再消费输入；否则新版 Paper 同时触发两套事件时会出现一次输入两次回调。
     */
    private volatile boolean modernChatRegistered = false;

    public ChatInputManager(XrSearch plugin) {
        this((XrSearchContext) plugin);
    }

    public ChatInputManager(XrSearchContext plugin) {
        this.plugin = plugin;
    }

    /** 请求玩家输入；绑定当前编辑的 LootTable 对象身份，重载后旧表对象失效。 */
    public void request(Player player, LootTable table, String prompt, Consumer<String> callback) {
        if (player == null || table == null || callback == null) {
            return;
        }
        waiting.put(player.getUniqueId(), new PendingInput(table, callback));
        player.sendMessage(prompt);
        player.sendMessage(plugin.getMessages().get("editor.input-cancel"));
    }

    /** 玩家是否正在输入 */
    public boolean isWaiting(Player player) {
        return waiting.containsKey(player.getUniqueId());
    }

    /** 取消输入 */
    public void cancel(Player player) {
        waiting.remove(player.getUniqueId());
    }

    /** 重载/关服前取消所有等待中的输入，避免旧表拿到新配置后继续写盘 */
    public void cancelAll() {
        waiting.clear();
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent event) {
        if (modernChatRegistered) {
            return;
        }
        if (handleMessage(event.getPlayer(), event.getMessage())) {
            event.setCancelled(true);
        }
    }

    /**
     * Paper/Folia 1.19+ 使用 AsyncChatEvent（Adventure Component），
     * 经典 AsyncPlayerChatEvent 不一定再触发。这里反射注册现代事件，
     * 保证 GUI 编辑器的聊天输入在 Paper/Folia 新版本也能用。
     */
    public boolean registerModernChatEvent() {
        try {
            Class<?> eventClass = Class.forName("io.papermc.paper.event.player.AsyncChatEvent");
            final Method getPlayer = eventClass.getMethod("getPlayer");
            final Method getMessage = eventClass.getMethod("getMessage");
            final Method setCancelled = eventClass.getMethod("setCancelled", boolean.class);
            Class<?> componentClass = Class.forName("net.kyori.adventure.text.Component");
            Class<?> serializerClass = Class.forName(
                    "net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
            final Object serializer = serializerClass.getMethod("plainText").invoke(null);
            final Method serialize = serializerClass.getMethod("serialize", componentClass);
            Bukkit.getPluginManager().registerEvent(eventClass.asSubclass(Event.class), new Listener() {
            }, EventPriority.LOWEST, new EventExecutor() {
                @Override
                public void execute(Listener listener, Event event) {
                    try {
                        Object playerObject = getPlayer.invoke(event);
                        if (!(playerObject instanceof Player)) {
                            return;
                        }
                        Player player = (Player) playerObject;
                        Object component = getMessage.invoke(event);
                        String message = String.valueOf(serialize.invoke(serializer, component));
                        if (handleMessage(player, message)) {
                            try {
                                setCancelled.invoke(event, true);
                            } catch (Throwable t) {
                                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/gui/ChatInputManager.java:127", t);
                                // 其它插件已取消时忽略
                            }
                        }
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/gui/ChatInputManager.java:131", t);
                        // 反射失败时保留经典事件路径，不影响其它聊天
                    }
                }
            }, (org.bukkit.plugin.Plugin) plugin);
            modernChatRegistered = true;
            return true;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/gui/ChatInputManager.java:138", t);
            // 旧版本没有 AsyncChatEvent，经典事件已经足够；标志保持 false。
            modernChatRegistered = false;
            return false;
        }
    }

    /** 返回是否消费了这条聊天（有等待中的输入） */
    private boolean handleMessage(final Player player, final String message) {
        if (player == null || message == null) {
            return false;
        }
        final PendingInput pending = waiting.remove(player.getUniqueId());
        if (pending == null) {
            return false;
        }
        final Consumer<String> callback = pending.callback;
        // 聊天事件是异步的，回到玩家区域线程再操作界面
        Scheduler.runFor(player, new Runnable() {
            @Override
            public void run() {
                if (!player.isOnline()) {
                    return;
                }
                if (!GuiListener.hasEditPermission(player)) {
                    plugin.getMessages().send(player, "general.no-permission");
                    return;
                }
                // 必须以对象身份校验：重载后即使同名表重新创建，旧回调也不得写入新表。
                if (pending.table == null || !plugin.getLootManager().isCurrent(pending.table)) {
                    plugin.getMessages().send(player, "editor.expired");
                    return;
                }
                if (message.equalsIgnoreCase("cancel") || message.equalsIgnoreCase("取消")) {
                    plugin.getMessages().send(player, "editor.input-cancelled");
                    return;
                }
                try {
                    callback.accept(message);
                } catch (Throwable exception) {
                    plugin.getMessages().send(player, "editor.input-invalid");
                    plugin.getLogger().warning("处理输入时出错: " + exception.getMessage());
                }
            }
        });
        return true;
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        waiting.remove(event.getPlayer().getUniqueId());
    }
}
