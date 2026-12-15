package com.xrsearch;

import com.xrsearch.command.XrCommand;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.Messages;
import com.xrsearch.config.Settings;
import com.xrsearch.gui.ChatInputManager;
import com.xrsearch.gui.GuiListener;
import com.xrsearch.hook.PlaceholderHook;
import com.xrsearch.hook.VaultHook;
import com.xrsearch.hook.ItemsAdderHook;
import com.xrsearch.listener.BlockListener;
import com.xrsearch.listener.PlayerListener;
import com.xrsearch.listener.SearchListener;
import com.xrsearch.loot.LootManager;
import com.xrsearch.search.SearchManager;
import com.xrsearch.storage.SqlStorage;
import com.xrsearch.storage.Storage;
import com.xrsearch.storage.YamlStorage;
import com.xrsearch.web.WebEditorServer;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * XrSearch 主类。
 * <p>
 * 一个仿三角洲搜刮的高自由度战利品插件，
 * 兼容 1.8 ~ 26.4 的 Bukkit / Spigot / Paper / Purpur / Folia 服务端。
 * <p>
 * 主要功能：
 * <ul>
 *   <li>可视化搜刮界面：逐格揭示、进度条、音效、粒子</li>
 *   <li>战利品表：权重、概率、数量、稀有度、自动附魔、命令奖励</li>
 *   <li>个人 / 全局两种模式，支持冷却与重置</li>
 *   <li>自定义方块、指定坐标洒落</li>
 *   <li>全套 GUI 编辑器，无需手改配置</li>
 * </ul>
 */
public final class XrSearch extends JavaPlugin {

    private static volatile XrSearch instance;

    /**
     * 配置与消息对象按“整体快照”替换：/xrs reload 先构建完整的新对象，再一次性赋值。
     * Folia 区域线程不会看到某个 Map 被 clear 到一半的中间状态，正在进行的会话也继续持有旧快照。
     */
    private volatile Settings settings;
    private volatile Messages messages;
    private volatile LootManager lootManager;
    private volatile Storage storage;
    private volatile SearchManager searchManager;
    private volatile ChatInputManager chatInput;
    private volatile Scheduler.TaskHandle saveTask;
    private volatile WebEditorServer webEditor;
    private volatile com.xrsearch.search.SlotProgress slotProgress;
    /** 数据库不可用时记录可读原因；null 表示当前存储没有降级。 */
    private volatile String storageFallbackReason;

    public static XrSearch getInstance() {
        return instance;
    }

    @Override
    public void onEnable() {
        instance = this;
        long startTime = System.currentTimeMillis();

        try {
            enableComponents(startTime);
        } catch (Throwable failure) {
            getLogger().log(java.util.logging.Level.SEVERE,
                    "XrSearch 启动失败，正在回滚已启动组件；请根据下方原因修复后重启。", failure);
            rollbackEnable();
            if (failure instanceof RuntimeException) {
                throw (RuntimeException) failure;
            }
            if (failure instanceof Error) {
                throw (Error) failure;
            }
            throw new IllegalStateException("XrSearch 启动失败", failure);
        }
    }

    /** 分阶段启动；任一步抛异常都由 onEnable 统一回滚。 */
    private void enableComponents(long startTime) {
        // 1. 版本探测
        Compat.init();
        Scheduler.init(this);

        // 2. 配置文件
        saveDefaultConfig();
        cleanupRemovedData();
        settings = new Settings(this);
        settings.load();
        messages = new Messages(this);
        messages.load();
        slotProgress = new com.xrsearch.search.SlotProgress(this);

        // 3. 战利品表
        lootManager = new LootManager(this);
        lootManager.loadAll();

        // 4. 存储
        storage = createStorage();

        // 5. 搜刮点
        searchManager = new SearchManager(this, storage);
        searchManager.load();

        // 6. 软依赖
        VaultHook.init();
        PlaceholderHook.init();
        com.xrsearch.hook.WorldGuardHook.init(this);
        ItemsAdderHook.init(this);
        com.xrsearch.hook.CraftEngineHook.init(this);
        webEditor = new WebEditorServer(this);
        webEditor.start();

        // 7. 命令
        chatInput = new ChatInputManager(this);
        // Paper/Folia 1.19+ 的现代聊天事件；旧版没有该类时静默跳过。
        chatInput.registerModernChatEvent();
        XrCommand command = new XrCommand(this);
        // 主命令是 xrs；旧版曾用 xrsearch，保留兜底避免核心差异。
        org.bukkit.command.PluginCommand pluginCommand = getCommand("xrs");
        if (pluginCommand == null) {
            pluginCommand = getCommand("xrsearch");
        }
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        }

        // 8. 监听器
        getServer().getPluginManager().registerEvents(new PlayerListener(this), this);
        getServer().getPluginManager().registerEvents(new BlockListener(this), this);
        getServer().getPluginManager().registerEvents(new SearchListener(this), this);
        getServer().getPluginManager().registerEvents(new GuiListener(this), this);
        getServer().getPluginManager().registerEvents(chatInput, this);

        // 9. 自动保存
        startSaveTask();

        // 10. 启动信息
        getLogger().info("==============================================");
        getLogger().info("  XrSearch v" + getDescription().getVersion() + " 启动完成");
        getLogger().info("  服务端: " + Compat.version() + " (" + Compat.compatName() + ")");
        getLogger().info("  战利品表: " + lootManager.getTables().size() + " 张");
        getLogger().info("  搜刮点: " + searchManager.size() + " 个");
        getLogger().info("  存储: " + storage.name());
        String economy = !settings.economyEnabled ? "已关闭"
                : (VaultHook.isEnabled() ? "已连接 Vault" : "未安装 Vault");
        getLogger().info("  经济: " + economy);
        getLogger().info("  耗时: " + (System.currentTimeMillis() - startTime) + " ms");
        getLogger().info("==============================================");
    }

    /** 清理已移除玩法遗留的数据文件，避免旧版本升级后继续占用磁盘。 */
    private void cleanupRemovedData() {
        java.io.File votes = new java.io.File(getDataFolder(), "votes.yml");
        if (votes.isFile() && votes.delete()) {
            getLogger().info("已删除旧版投票队列 votes.yml。");
        }
    }

    private void startSaveTask() {
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        long interval = Math.max(30L, settings.saveInterval) * 20L;
        saveTask = Scheduler.runTimer(new Runnable() {
            @Override
            public void run() {
                try {
                    storage.save();
                } catch (Throwable ignored) {
                    // 忽略
                }
            }
        }, interval, interval);
    }

    @Override
    public void onDisable() {
        shutdownComponents();
        if (instance == this) {
            instance = null;
        }
        getLogger().info("XrSearch 已关闭；若上方有保存警告，请按提示检查对应文件或数据库。");
    }

    /** 关服与启动失败回滚共用；所有步骤幂等，重复调用不会二次写盘/二次关闭。 */
    private void rollbackEnable() {
        shutdownComponents();
        if (instance == this) {
            instance = null;
        }
    }

    private void shutdownComponents() {
        if (saveTask != null) {
            saveTask.cancel();
            saveTask = null;
        }
        if (webEditor != null) {
            try {
                webEditor.stop();
            } catch (Throwable exception) {
                getLogger().warning("关闭网页编辑器失败: " + exception.getMessage());
            }
            webEditor = null;
        }
        if (searchManager != null) {
            try {
                searchManager.shutdown();
            } catch (Throwable exception) {
                getLogger().warning("关闭搜刮会话失败: " + exception.getMessage());
            }
            try {
                // 和 /xrs reload 一样，只有内存里确实有待保存的改动才落盘，
                // 避免关服时用旧点位覆盖管理员手工编辑的 points.yml。
                searchManager.flushIfDirty();
            } catch (Throwable exception) {
                getLogger().warning("关服保存 points.yml 失败: " + exception.getMessage());
            }
            searchManager = null;
        }
        if (chatInput != null) {
            chatInput.cancelAll();
            chatInput = null;
        }
        if (storage != null) {
            try {
                storage.close();
            } catch (Throwable exception) {
                getLogger().warning("关闭存储失败: " + exception.getMessage());
            }
            storage = null;
        }
    }

    /** 根据配置创建存储后端 */
    private Storage createStorage() {
        storageFallbackReason = null;
        String type = settings.storageType == null ? "H2" : settings.storageType.toUpperCase(java.util.Locale.ROOT);
        if ("H2".equals(type) || "MYSQL".equals(type)) {
            SqlStorage sqlStorage = new SqlStorage(this, settings, type);
            try {
                sqlStorage.init();
                if (sqlStorage.isAvailable()) {
                    storageFallbackReason = null;
                    return sqlStorage;
                }
            } catch (Throwable exception) {
                getLogger().warning(type + " 初始化异常: " + safeMessage(exception));
            }
            String reason = sqlStorage.failureReason();
            if (reason == null || reason.trim().isEmpty()) {
                reason = type + " 未就绪";
            }
            // 初始化失败时可能已经建好连接池；不关闭会占着 H2 文件锁/数据库连接，
            // 回退到 YAML 后这些连接也不会再有人使用。
            sqlStorage.close();
            storageFallbackReason = reason;
            getLogger().severe("数据库存储不可用（" + reason + "），已降级为 YAML 存储。");
            getLogger().severe("降级期间只读写独立文件 data.yml，不会自动写回数据库，数据库与 YAML 可能分离。");
            getLogger().severe("恢复数据库后请先停服备份 data.yml，再启动执行 /xrs migrate 显式合并；不要直接删除任一方数据。");
        }
        YamlStorage yamlStorage = new YamlStorage(this);
        // YAML 没有在构造函数里读文件；必须显式初始化，否则 data.yml 永远不会创建
        yamlStorage.init();
        return yamlStorage;
    }

    /** 当前存储状态；数据库降级时明确带上原因，供 /xrs status 与启动日志使用。 */
    public String getStorageStatus() {
        Storage current = storage;
        if (current == null) {
            return "未初始化";
        }
        String reason = storageFallbackReason;
        return reason == null ? current.name() : current.name() + "（已降级：" + reason + "）";
    }

    /** 是否处于“数据库不可用、临时使用 YAML”的降级状态。 */
    public boolean isStorageDegraded() {
        return storageFallbackReason != null;
    }

    /**
     * 把 data.yml 显式合并到当前 SQL 库；仅数据库存储可用时有效。
     * 降级为 YAML 时必须先恢复数据库并重启，不能在 YAML 上执行。
     *
     * @return 导入条数；不可用/失败返回 -1
     */
    public int migrateYamlToDatabase() {
        Storage current = storage;
        if (!(current instanceof SqlStorage)) {
            return -1;
        }
        SqlStorage sql = (SqlStorage) current;
        if (!sql.isAvailable()) {
            return -1;
        }
        return sql.importFromYaml(new java.io.File(getDataFolder(), "data.yml"));
    }

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty()
                ? failure.getClass().getSimpleName() : message;
    }

    /** 重载全部配置（/xrs reload）。保留 void 入口，兼容已有外部调用。 */
    public void reloadAll() {
        reloadAllChecked();
    }

    /**
     * 重载全部配置，并返回是否真正完成。
     * 有搜刮会话未能在安全窗口内结束时返回 false，调用方不能误报“已重载”。
     */
    public boolean reloadAllChecked() {
        reloadConfig();

        // 先在旁路构建完整快照，任何一步失败都不会动到正在运行的旧配置。
        Settings nextSettings = new Settings(this);
        nextSettings.load();
        Messages nextMessages = new Messages(this);
        nextMessages.load();

        // 重载期间拒绝新的搜刮入口，避免区域线程在 points/loot 表替换到一半时读到旧对象。
        searchManager.beginReload();
        try {
            int active = searchManager.activeSessions();
            if (active > 0) {
                getLogger().warning("重载前结束 " + active + " 个正在进行的搜刮会话，避免界面状态悬空。");
                if (!searchManager.endAllSessions("search.cancelled")) {
                    getLogger().warning("仍有搜刮会话未能结束，已取消本次重载；请等玩家关闭界面后重试。");
                    return false;
                }
            }
            // 只有存在待重试/未落盘的改动时才先同步写盘；
            // 否则会把管理员刚编辑的 points.yml 用旧内存数据覆盖掉。
            searchManager.flushIfDirty();
            // 编辑器/聊天输入都持有旧 LootTable 对象；先关闭，避免重载后旧引用覆盖新配置。
            closeEditorViews();
            lootManager.loadAll();

            // 三个引用一次性切换：旧会话继续使用它创建时捕获的旧 Settings/Messages。
            settings = nextSettings;
            messages = nextMessages;
            // 旧缓存键包含旧显示名/底色/模型数据；重载后清掉，避免缓存长期积累失效物品。
            if (slotProgress != null) {
                slotProgress.clearCache();
            }
            searchManager.setSettings(nextSettings);
            searchManager.load();

            VaultHook.init();
            PlaceholderHook.init();
            ItemsAdderHook.init(this);
            com.xrsearch.hook.CraftEngineHook.init(this);
            // 挂钩开关也支持 /xrs reload；事件监听器内部有单次注册保护，
            // 不会因为反复重载而重复发奖。
            com.xrsearch.hook.WorldGuardHook.init(this);
            // 网页编辑器可能在上一次启动时是关闭的（webEditor == null），
            // reload 打开开关后也必须能补启动；反向关闭同理。
            if (webEditor != null) {
                webEditor.stop();
                webEditor = null;
            }
            if (settings.webEditorEnabled) {
                webEditor = new WebEditorServer(this);
                webEditor.start();
            }
            // 让 /xrs reload 也能应用保存间隔
            startSaveTask();
            return true;
        } finally {
            searchManager.endReload();
        }
    }

    // ============================================================
    //  Getter
    // ============================================================

    public Settings getSettings() {
        return settings;
    }

    public Messages getMessages() {
        return messages;
    }

    /** 格内百分比物品构造器；底色与显示名每次由 SearchSession 按当前配置传入，支持热重载。 */
    public com.xrsearch.search.SlotProgress getSlotProgress() {
        return slotProgress;
    }

    public LootManager getLootManager() {
        return lootManager;
    }

    public Storage getStorage() {
        return storage;
    }

    public SearchManager getSearchManager() {
        return searchManager;
    }

    /** 网页编辑器实例；未启用或启动失败时为 null */
    public WebEditorServer getWebEditor() {
        return webEditor;
    }

    public ChatInputManager getChatInput() {
        return chatInput;
    }

    /**
     * 关闭所有编辑器界面并取消等待中的聊天输入。
     * 供 /xrs reload 与网页编辑器热重载使用：旧界面持有的 LootTable 已被替换，
     * 继续操作会把新配置覆盖回旧值。
     */
    public void closeEditorViews() {
        if (chatInput != null) {
            chatInput.cancelAll();
        }
        try {
            java.util.Collection<? extends org.bukkit.entity.Player> onlinePlayers =
                    getServer().getOnlinePlayers();
            if (!Compat.isFolia()) {
                for (org.bukkit.entity.Player online : onlinePlayers) {
                    closeEditorIfOpen(online);
                }
                return;
            }
            // Folia 不允许从全局线程读取/关闭玩家背包，必须回到玩家所属区域线程；
            // 重载表之前还要等这些关闭任务完成，避免旧 GUI 在表替换后继续持有旧对象。
            final java.util.concurrent.CountDownLatch done =
                    new java.util.concurrent.CountDownLatch(onlinePlayers.size());
            for (final org.bukkit.entity.Player online : onlinePlayers) {
                if (Scheduler.isOwnedByCurrentRegion(online)) {
                    // 命令/事件就在该玩家区域线程上执行；再排队会等到下一 tick，
                    // 而当前线程正等待 latch，会造成 3 秒超时。直接关闭。
                    try {
                        closeEditorIfOpen(online);
                    } finally {
                        done.countDown();
                    }
                    continue;
                }
                Scheduler.TaskHandle handle = Scheduler.runFor(online, new Runnable() {
                    @Override
                    public void run() {
                        try {
                            closeEditorIfOpen(online);
                        } finally {
                            done.countDown();
                        }
                    }
                });
                if (handle == null || !handle.isScheduled()) {
                    done.countDown();
                }
            }
            try {
                if (!done.await(3L, java.util.concurrent.TimeUnit.SECONDS)) {
                    getLogger().warning("等待编辑器界面关闭超时，将继续重载战利品表。");
                }
            } catch (InterruptedException interrupted) {
                // 共享主线程/重载线程不能被留下中断标记；清理任务已到此为止，
                // 继续后续重载即可，下一次等待会重新响应中断。
                Thread.interrupted();
                getLogger().warning("等待编辑器界面关闭被中断，已清理中断标记并继续。");
            }
        } catch (Throwable ignored) {
            // 关服/混合端可能没有在线玩家接口，不影响数据保存
        }
    }

    private void closeEditorIfOpen(org.bukkit.entity.Player online) {
        if (online == null || !online.isOnline()) {
            return;
        }
        try {
            org.bukkit.inventory.InventoryHolder holder =
                    online.getOpenInventory().getTopInventory().getHolder();
            if (holder instanceof com.xrsearch.gui.EditorHolder) {
                online.closeInventory();
            }
        } catch (Throwable ignored) {
            // 玩家刚好下线时忽略
        }
    }
}
