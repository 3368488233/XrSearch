package com.xrsearch;

import com.xrsearch.command.XrCommand;
import com.xrsearch.compat.Compat;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.config.Messages;
import com.xrsearch.config.SettingsSnapshot;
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
import com.xrsearch.search.SlotProgress;
import com.xrsearch.storage.StorageHealth;
import java.util.logging.Level;
import com.xrsearch.hook.WorldGuardHook;
import com.xrsearch.hook.CraftEngineHook;
import org.bukkit.command.PluginCommand;
import java.util.Locale;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryHolder;
import com.xrsearch.gui.EditorHolder;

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
public final class XrSearch extends JavaPlugin implements XrSearchContext {

    private static volatile XrSearch instance;

    /**
     * 配置与消息对象按“整体快照”替换：/xrs reload 先构建完整的新对象，再一次性赋值。
     * Folia 区域线程不会看到某个 Map 被 clear 到一半的中间状态，正在进行的会话也继续持有旧快照。
     */
    private volatile SettingsSnapshot settings;
    private volatile Messages messages;
    private volatile LootManager lootManager;
    private volatile Storage storage;
    private volatile SearchManager searchManager;
    private volatile ChatInputManager chatInput;
    private volatile Scheduler.TaskHandle saveTask;
    private volatile WebEditorServer webEditor;
    private volatile SlotProgress slotProgress;
    /** P0-02：领奖 WAL 恢复线程只在 VaultHook.init() 完成后启动，失败记录定时重试。 */
    private volatile boolean claimRecoveryRunning;
    private volatile Thread claimRecoveryThread;
    /** 数据库不可用时记录可读原因；null 表示当前存储没有降级。 */
    private final StorageHealth storageHealth =
            new StorageHealth();

    public static XrSearch getInstance() {
        return instance;
    }

    private static synchronized void setInstance(XrSearch plugin) {
        instance = plugin;
    }

    private static synchronized void clearInstance(XrSearch plugin) {
        if (instance == plugin) {
            instance = null;
        }
    }

    @Override
    public void onEnable() {
        setInstance(this);
        long startTime = System.currentTimeMillis();

        try {
            enableComponents(startTime);
        } catch (Throwable failure) {
            getLogger().log(Level.SEVERE,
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
        settings = SettingsSnapshot.load(this);
        messages = new Messages(this);
        messages.load();
        slotProgress = new SlotProgress(this);

        // 3. 战利品表
        lootManager = new LootManager(this);
        lootManager.loadAll();

        // 4. 存储
        storage = createStorage();

        // 5. 搜刮点
        searchManager = new SearchManager(this, storage);
        searchManager.load();
        // 6. 软依赖（必须先完成 VaultHook.init，再启动领奖 WAL 恢复线程）
        VaultHook.init();
        PlaceholderHook.init();
        WorldGuardHook.init(this);
        ItemsAdderHook.init(this);
        CraftEngineHook.init(this);
        startClaimRecoveryThread();
        webEditor = new WebEditorServer(this);
        webEditor.start();

        // 7. 命令
        chatInput = new ChatInputManager(this);
        // Paper/Folia 1.19+ 的现代聊天事件；旧版没有该类时才注册经典事件，
        // 避免两套事件同时触发导致一次输入执行两次回调。
        boolean modernChat = chatInput.registerModernChatEvent();
        XrCommand command = new XrCommand(this);
        // 主命令是 xrs；旧版曾用 xrsearch，保留兜底避免核心差异。
        PluginCommand pluginCommand = getCommand("xrs");
        if (pluginCommand == null) {
            pluginCommand = getCommand("xrsearch");
        }
        if (pluginCommand != null) {
            pluginCommand.setExecutor(command);
            pluginCommand.setTabCompleter(command);
        } else {
            getLogger().severe("plugin.yml 缺少 xrs/xrsearch 命令声明，游戏内命令不可用。");
        }

        // 8. 监听器
        getServer().getPluginManager().registerEvents(new PlayerListener(this), this);
        getServer().getPluginManager().registerEvents(new BlockListener(this), this);
        getServer().getPluginManager().registerEvents(new SearchListener(this), this);
        getServer().getPluginManager().registerEvents(new GuiListener(this), this);
        if (!modernChat) {
            getServer().getPluginManager().registerEvents(chatInput, this);
        }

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

    /**
     * P0-02：在 VaultHook.init() 完成后异步恢复未决领奖 WAL。
     * Vault 未启用、退款 false/异常时保留未决记录并按 30 秒间隔重试；全部处理完自动退出。
     */
    private void startClaimRecoveryThread() {
        claimRecoveryRunning = true;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (claimRecoveryRunning) {
                    SearchManager manager = searchManager;
                    Storage store = storage;
                    if (manager == null || store == null) {
                        return;
                    }
                    boolean pending;
                    try {
                        manager.recoverPendingClaims();
                        pending = !store.pendingClaims().isEmpty();
                    } catch (Throwable failure) {
                        getLogger().warning("启动领奖 WAL 恢复失败，将保留记录重试: " + safeMessage(failure));
                        pending = true;
                    }
                    if (!pending) {
                        return;
                    }
                    try {
                        Thread.sleep(30000L);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }, "XrSearch-Claim-Recovery");
        thread.setDaemon(true);
        claimRecoveryThread = thread;
        try {
            thread.start();
        } catch (Throwable failure) {
            claimRecoveryRunning = false;
            claimRecoveryThread = null;
            getLogger().warning("无法启动领奖 WAL 恢复线程: " + safeMessage(failure));
        }
    }

    private void stopClaimRecoveryThread() {
        claimRecoveryRunning = false;
        Thread thread = claimRecoveryThread;
        claimRecoveryThread = null;
        if (thread != null) {
            try {
                thread.interrupt();
            } catch (Throwable failure) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/XrSearch.java:claim-recovery-stop", failure);
            }
        }
    }

    private void awaitClaimRecoveryThread(long timeoutMillis) {
        Thread thread = claimRecoveryThread;
        if (thread == null || thread == Thread.currentThread()) {
            return;
        }
        try {
            thread.join(timeoutMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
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
        Scheduler.TaskHandle handle = Scheduler.runTimer(new Runnable() {
            @Override
            public void run() {
                try {
                    storage.save();
                } catch (Throwable failure) {
                    // 自动保存失败必须可定位；存储实现内部已限流，这里补上调度层兜底。
                    getLogger().warning("自动保存失败（" + storage.name() + "）: " + safeMessage(failure));
                }
            }
        }, interval, interval);
        saveTask = handle;
        if (handle == null || !handle.isScheduled()) {
            getLogger().warning("自动保存任务未能调度，请检查服务端调度器状态。");
        }
    }

    @Override
    public void onDisable() {
        shutdownComponents();
        clearInstance(this);
        getLogger().info("XrSearch 已关闭；若上方有保存警告，请按提示检查对应文件或数据库。");
    }

    /** 关服与启动失败回滚共用；所有步骤幂等，重复调用不会二次写盘/二次关闭。 */
    private void rollbackEnable() {
        shutdownComponents();
        clearInstance(this);
    }

    private void shutdownComponents() {
        stopClaimRecoveryThread();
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
        final SearchManager closingSearch = searchManager;
        final Storage closingStorage = storage;
        if (closingSearch != null) {
            try {
                closingSearch.shutdown();
            } catch (Throwable exception) {
                getLogger().warning("关闭搜刮会话失败: " + exception.getMessage());
            }
        }
        if (chatInput != null) {
            chatInput.cancelAll();
            chatInput = null;
        }
        if (closingSearch != null || closingStorage != null) {
            // P0-02：关服落盘/连接池关闭属于阻塞 IO，放到专用线程执行；主线程只做有界等待。
            // 超时仍记录应急恢复文件，最终由下次启动提示服主恢复，绝不在主线程写盘。
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    // 先等待领奖恢复线程退出，避免它和存储关闭并发使用 ClaimJournal/数据库。
                    awaitClaimRecoveryThread(2000L);
                    if (closingSearch != null) {
                        try {
                            closingSearch.flushIfDirty();
                            if (!closingSearch.awaitPendingWrites(5000L)) {
                                java.io.File recovery = closingSearch.dumpEmergencyPoints();
                                if (recovery != null) {
                                    getLogger().warning("关服等待 points.yml 落盘未成功（超时或写盘失败），"
                                            + "已将待写点位数据应急保存到 " + recovery.getAbsolutePath()
                                            + "；下次启动会提示恢复，请勿直接删除该文件。");
                                } else {
                                    getLogger().warning("关服 points.yml 落盘未成功且应急保存也失败；"
                                            + "请检查插件目录权限与磁盘空间。");
                                }
                            }
                        } catch (Throwable exception) {
                            getLogger().warning("关服保存 points.yml 失败: " + exception.getMessage());
                        }
                    }
                    if (closingStorage != null) {
                        try {
                            closingStorage.close();
                        } catch (Throwable exception) {
                            getLogger().warning("关闭存储失败: " + exception.getMessage());
                        }
                    }
                }
            }, "XrSearch-Shutdown-IO");
            worker.setDaemon(true);
            worker.start();
            try {
                worker.join(6000L);
            } catch (InterruptedException interrupted) {
                Thread.interrupted();
                getLogger().warning("关服等待异步落盘被中断");
            }
            if (worker.isAlive()) {
                getLogger().warning("关服等待异步落盘超过 6 秒，已保留应急恢复路径供下次启动恢复");
            }
        }
        searchManager = null;
        storage = null;
    }

    /** 根据配置创建存储后端 */
    private Storage createStorage() {
        storageHealth.markHealthy();
        String type = settings.storageType == null ? "H2" : settings.storageType.toUpperCase(Locale.ROOT);
        if ("H2".equals(type) || "MYSQL".equals(type)) {
            final SqlStorage sqlStorage = new SqlStorage(this, settings, type);
            // P0-01：驱动连接/建表/连接池校验全部在专用异步线程完成，主线程绝不触碰 JDBC。
            Thread initializer = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        sqlStorage.init();
                    } catch (Throwable exception) {
                        getLogger().warning("数据库初始化异常: " + safeMessage(exception));
                    }
                }
            }, "XrSearch-Storage-Init");
            initializer.setDaemon(true);
            initializer.start();
            try {
                initializer.join(15000L);
            } catch (InterruptedException interrupted) {
                Thread.interrupted();
                getLogger().warning("等待数据库初始化被中断");
            }
            if (sqlStorage.isAvailable()) {
                storageHealth.markHealthy();
                return sqlStorage;
            }
            String reason = sqlStorage.failureReason();
            if (reason == null || reason.trim().isEmpty()) {
                reason = type + " 未就绪";
            }
            // 初始化失败时可能已经建好连接池；在 IO 线程关闭，避免主线程 JDBC。
            try {
                Thread closer = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        sqlStorage.close();
                    }
                }, "XrSearch-Storage-Init-Close");
                closer.setDaemon(true);
                closer.start();
                closer.join(3000L);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/XrSearch.java:363", t);
                // 失败关闭已记录
            }
            storageHealth.markDegraded(reason);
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
        return storageHealth.status(current.name());
    }

    /** 是否处于“数据库不可用、临时使用 YAML”的降级状态。 */
    public boolean isStorageDegraded() {
        return storageHealth.isDegraded();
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

    /** 异步重载阶段产出的完整不可变快照，主线程只做一次性引用替换（P0-02）。 */
    private static final class ReloadStage {
        SettingsSnapshot settings;
        Messages messages;
        com.xrsearch.loot.LootManager.StagedLoad loot;
        com.xrsearch.search.SearchPersistence.LoadStage points;
    }

    /**
     * 异步重载（推荐的公共入口）：文件读取、解析与快照构建全部投递到异步线程，完成后再把结果
     * 回传主线程一次性替换运行期引用（P0-02）。命令/区域线程不执行任何 FileUtil/YamlConfiguration IO。
     */
    public void reloadAllAsync(final java.util.function.Consumer<Boolean> callback) {
        try {
            searchManager.beginReload();
            boolean mainPrepared = false;
            try {
                int active = searchManager.activeSessions();
                if (active > 0) {
                    getLogger().warning("重载前结束 " + active + " 个正在进行的搜刮会话，避免界面状态悬空。");
                    if (!searchManager.endAllSessions("search.cancelled")) {
                        getLogger().warning("仍有搜刮会话未能结束，已取消本次重载；请等玩家关闭界面后重试。");
                        if (callback != null) {
                            callback.accept(Boolean.FALSE);
                        }
                        return;
                    }
                }
                // 编辑器/聊天输入都持有旧 LootTable 对象；先关闭，避免重载后旧引用覆盖新配置。
                closeEditorViews();
                mainPrepared = true;
            } finally {
                if (!mainPrepared) {
                    searchManager.endReload();
                }
            }
            com.xrsearch.compat.Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    final ReloadStage stage;
                    try {
                        stage = buildReloadStage();
                    } catch (Throwable exception) {
                        getLogger().warning("异步构建重载快照失败: " + safeMessage(exception));
                        scheduleReloadFinish(null, callback);
                        return;
                    }
                    scheduleReloadFinish(stage, callback);
                }
            });
        } catch (Throwable failure) {
            getLogger().warning("无法调度异步重载: " + failure.getMessage());
            try {
                searchManager.endReload();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/XrSearch.java:472", t);
                // 调度失败时恢复重载闸门已尽力完成。
            }
            if (callback != null) {
                callback.accept(Boolean.FALSE);
            }
        }
    }

    /** 仅在异步线程执行：读盘、解析并构建完整新快照，不修改任何运行期引用。 */
    private ReloadStage buildReloadStage() {
        // 存在未落盘改动时先在异步线程刷新，避免旧内存数据覆盖磁盘。
        searchManager.flushIfDirty();
        ReloadStage stage = new ReloadStage();
        java.io.File configFile = new java.io.File(getDataFolder(), "config.yml");
        org.bukkit.configuration.file.YamlConfiguration yamlConfig;
        if (configFile.isFile()) {
            yamlConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(configFile);
        } else {
            // config.yml 被管理员删除时按 jar 内默认配置构建独立快照，而不是空配置回退到硬编码默认。
            yamlConfig = new org.bukkit.configuration.file.YamlConfiguration();
            java.io.InputStream defaultsStream = getResource("config.yml");
            if (defaultsStream != null) {
                try {
                    yamlConfig = org.bukkit.configuration.file.YamlConfiguration.loadConfiguration(
                            new java.io.InputStreamReader(defaultsStream, java.nio.charset.StandardCharsets.UTF_8));
                } finally {
                    try {
                        defaultsStream.close();
                    } catch (java.io.IOException closeFailure) {
                        getLogger().warning("关闭默认配置资源流失败: " + closeFailure.getMessage());
                    }
                }
            }
        }
        stage.settings = SettingsSnapshot.load(this, yamlConfig);
        Messages nextMessages = new Messages(this);
        nextMessages.load();
        stage.messages = nextMessages;
        stage.loot = lootManager.stageLoad();
        stage.points = searchManager.stageLoad();
        return stage;
    }

    private void scheduleReloadFinish(final ReloadStage stage, final java.util.function.Consumer<Boolean> callback) {
        Runnable finish = new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    ok = stage != null && applyReloadStage(stage);
                } catch (Throwable exception) {
                    getLogger().warning("应用重载快照失败: " + safeMessage(exception));
                    ok = false;
                } finally {
                    searchManager.endReload();
                }
                if (callback != null) {
                    callback.accept(Boolean.valueOf(ok));
                }
            }
        };
        try {
            com.xrsearch.compat.Scheduler.run(finish);
        } catch (Throwable refused) {
            getLogger().warning("重载结果回调调度失败: " + refused.getMessage());
            try {
                searchManager.endReload();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/XrSearch.java:540", t);
                // 调度失败后尽量恢复访问。
            }
            if (callback != null) {
                callback.accept(Boolean.FALSE);
            }
        }
    }

    /** 主线程一次性应用异步阶段构建的配置、语言、战利品表与点位快照。 */
    private boolean applyReloadStage(ReloadStage stage) {
        lootManager.applyStagedLoad(stage.loot);
        searchManager.applyStagedLoad(stage.points);
        // 三个引用一次性切换：旧会话继续使用它创建时捕获的旧 Settings/Messages。
        settings = stage.settings;
        messages = stage.messages;
        // 旧缓存键包含旧显示名/底色/模型数据；重载后清掉，避免缓存长期积累失效物品。
        if (slotProgress != null) {
            slotProgress.clearCache();
        }
        searchManager.setSettings(stage.settings);

        VaultHook.init();
        PlaceholderHook.init();
        ItemsAdderHook.init(this);
        CraftEngineHook.init(this);
        // 挂钩开关也支持 /xrs reload；事件监听器内部有单次注册保护，
        // 不会因为反复重载而重复发奖。
        WorldGuardHook.init(this);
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
    }

    /**
     * 重载全部配置。保留 void 兼容签名，但服务器主线程/区域线程调用会立即失败关闭（记录警告并返回），
     * 绝不执行配置读取、战利品表加载或 points 写盘；生产热路径请使用 {@link #reloadAllAsync}。
     */
    public void reloadAll() {
        if (ServerThreads.isServerThread()) {
            logServerThreadSyncReloadRejected("reloadAll");
            return;
        }
        reloadAllChecked();
    }

    /**
     * 重载全部配置，并返回是否真正完成。
     * 有搜刮会话未能在安全窗口内结束时返回 false，调用方不能误报“已重载”。
     * 服务器主线程/区域线程调用立即返回 false 且不执行任何文件 IO；请使用异步入口
     * {@link #reloadAllAsync(java.util.function.Consumer)}。
     */
    public boolean reloadAllChecked() {
        if (ServerThreads.isServerThread()) {
            logServerThreadSyncReloadRejected("reloadAllChecked");
            return false;
        }
        reloadConfig();

        // 先在旁路构建完整快照，任何一步失败都不会动到正在运行的旧配置。
        SettingsSnapshot nextSettings = SettingsSnapshot.load(this);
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
            CraftEngineHook.init(this);
            // 挂钩开关也支持 /xrs reload；事件监听器内部有单次注册保护，
            // 不会因为反复重载而重复发奖。
            WorldGuardHook.init(this);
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

    private void logServerThreadSyncReloadRejected(String api) {
        try {
            getLogger().warning("拒绝在服务器主线程/区域线程同步执行 " + api
                    + "（禁止文件 IO）；请改用异步入口 reloadAllAsync(Consumer<Boolean>)。");
        } catch (Throwable ignored) {
            // 测试/未初始化插件宿主没有可用 logger 时也要保持 fail-fast。
        }
    }

    // ============================================================
    //  Getter
    // ============================================================

    public SettingsSnapshot getSettings() {
        return settings;
    }

    public Messages getMessages() {
        return messages;
    }

    /** 格内百分比物品构造器；底色与显示名每次由 SearchSession 按当前配置传入，支持热重载。 */
    public SlotProgress getSlotProgress() {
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
            java.util.Collection<? extends Player> onlinePlayers =
                    getServer().getOnlinePlayers();
            if (!Compat.isFolia()) {
                for (Player online : onlinePlayers) {
                    closeEditorIfOpen(online);
                }
                return;
            }
            // Folia 不允许从全局线程读取/关闭玩家背包。这里只投递关闭任务，不等待：
            // 全局 tick 线程等待玩家区域任务可能自锁并触发看门狗；而且 GuiListener
            // 在点击时会用 lootManager.isCurrent(table) 拒绝旧表，关闭晚一 tick 不会写回旧配置。
            for (final Player online : onlinePlayers) {
                if (Scheduler.isOwnedByCurrentRegion(online)) {
                    closeEditorIfOpen(online);
                    continue;
                }
                Scheduler.runFor(online, new Runnable() {
                    @Override
                    public void run() {
                        closeEditorIfOpen(online);
                    }
                });
            }
        } catch (Throwable failure) {
            // 关服/混合端可能没有在线玩家接口，不影响数据保存，但必须留下可排查线索。
            getLogger().warning("关闭编辑器界面时读取在线玩家失败: " + safeMessage(failure));
        }
    }

    private void closeEditorIfOpen(Player online) {
        if (online == null || !online.isOnline()) {
            return;
        }
        try {
            InventoryHolder holder =
                    online.getOpenInventory().getTopInventory().getHolder();
            if (holder instanceof EditorHolder) {
                online.closeInventory();
            }
        } catch (Throwable failure) {
            // 玩家刚好下线时常见；调试模式保留线索，不打断重载。
            if (settings != null && settings.debug) {
                getLogger().warning("检查编辑器界面失败（玩家可能已下线）: " + safeMessage(failure));
            }
        }
    }
}
