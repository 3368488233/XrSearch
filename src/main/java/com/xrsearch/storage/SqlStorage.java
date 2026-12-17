package com.xrsearch.storage;

import com.xrsearch.compat.Scheduler;
import com.xrsearch.config.SettingsSnapshot;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * SQL 存储（H2 / MySQL / MariaDB 共用一套实现）。
 * <p>
 * H2 是默认存储：数据保存在 plugins/XrSearch/xrsearch.mv.db，单文件、免安装，
 * 适合单机服和小服；MySQL / MariaDB 适合群组服，多台子服连同一个库即可同步冷却。
 * <p>
 * 驱动已经内置在插件 jar 中，开箱即用，不需要服务端额外安装。
 */
public final class SqlStorage implements Storage {

    /** 数据库方言 */
    public enum Dialect {
        H2, MYSQL
    }

    private final JavaPlugin plugin;
    private final File dataFolder;
    private final Logger logger;
    private final Dialect dialect;
    private final String table;
    private final String h2File;
    private final String mysqlHost;
    private final int mysqlPort;
    private final String mysqlDatabase;
    private final String mysqlUsername;
    private final String mysqlPassword;
    private final boolean mysqlSsl;
    private final String mysqlServerTimezone;
    /** 测试专用连接地址；非空时跳过内嵌驱动隔离加载，走测试类路径的 JDBC 驱动。 */
    private final String overrideUrl;
    private String url;
    private String username;
    private String password;
    private volatile boolean available = false;
    private volatile boolean closed = false;
    /** 最近一次初始化失败的简明原因；供主类明确提示降级，不吞异常。 */
    private volatile String failureReason;
    /** H2/MySQL 共用连接池；H2 复用连接可显著降低单文件库的冷却查询开销 */
    private final Deque<Connection> pool = new ArrayDeque<Connection>();
    /** 同时借出的连接上限，避免千人服瞬时把 MySQL max_connections 打满 */
    private final Semaphore permits;
    private int poolSize = 4;
    /** 驱动由独立 ClassLoader 从内嵌 jar 加载，主类路径不暴露第三方驱动包名。 */
    private JdbcDriverLoader driverLoader;
    private Driver driver;
    /** 冷却写入合并队列：搜刮热路径只入队，后台线程批量 MERGE/INSERT，避免每次开箱一次 JDBC 往返。 */
    private final ConcurrentLinkedQueue<PendingWrite> pendingWrites =
            new ConcurrentLinkedQueue<PendingWrite>();
    /** 尚未落库的最新写入覆盖值；写入入队后立即参与读取，防止 1 秒合并窗口内重复开箱绕过冷却。 */
    private final ConcurrentHashMap<String, Long> pendingLatest =
            new ConcurrentHashMap<String, Long>();
    /** 同一时间只排一个刷盘任务，避免并发写各自触发无意义的后台任务。 */
    private final AtomicBoolean flushTaskScheduled = new AtomicBoolean(false);
    /** 批量刷盘与删除/关服串行，保证 reset 不会被晚到的队列写回覆盖。 */
    private final Object flushMonitor = new Object();
    private final AtomicInteger batchFlushCount = new AtomicInteger();
    private volatile Scheduler.TaskHandle flushTimer;
    private static final int BATCH_SIZE = 100;
    private static final long FLUSH_INTERVAL_MILLIS = 1000L;

    /** 一条待落库的冷却写入；合并时同一 uuid+pointKey 只保留最新时间。 */
    private static final class PendingWrite {
        final UUID uuid;
        final String pointKey;
        final long time;
        final Consumer<Boolean> callback;

        PendingWrite(UUID uuid, String pointKey, long time, Consumer<Boolean> callback) {
            this.uuid = uuid;
            this.pointKey = pointKey;
            this.time = time;
            this.callback = callback;
        }
    }

    /** 批内合并后的一行写入，携带所有被合并写请求的回调。 */
    private static final class MergedWrite {
        final UUID uuid;
        final String pointKey;
        long time;
        final List<Consumer<Boolean>> callbacks = new ArrayList<Consumer<Boolean>>();

        MergedWrite(UUID uuid, String pointKey) {
            this.uuid = uuid;
            this.pointKey = pointKey;
        }
    }

    public SqlStorage(JavaPlugin plugin, SettingsSnapshot settings, String type) {
        this(plugin, plugin.getDataFolder(), plugin.getLogger(), type,
                settings.mysqlPrefix, settings.mysqlPoolSize, settings.h2File,
                settings.mysqlHost, settings.mysqlPort, settings.mysqlDatabase,
                settings.mysqlUsername, settings.mysqlPassword, settings.mysqlSsl,
                settings.mysqlServerTimezone, null, null, null);
    }

    /** 测试用：直接连接指定 JDBC URL（例如 H2 内存库），驱动来自测试类路径。 */
    static SqlStorage forTesting(Logger logger, File dataFolder, String url,
                                 String user, String password, String prefix, int poolSize) {
        return new SqlStorage(null, dataFolder, logger, "H2", prefix, poolSize, null,
                null, 0, null, user, password, false, "Asia/Shanghai", url, user, password);
    }

    private SqlStorage(JavaPlugin plugin, File dataFolder, Logger logger, String type,
                       String prefixRaw, int configuredPoolSize, String h2File,
                       String mysqlHost, int mysqlPort, String mysqlDatabase,
                       String mysqlUsername, String mysqlPassword, boolean mysqlSsl,
                       String mysqlServerTimezone,
                       String overrideUrl, String overrideUser, String overridePassword) {
        this.plugin = plugin;
        this.dataFolder = dataFolder;
        this.logger = logger;
        this.dialect = "H2".equalsIgnoreCase(type) ? Dialect.H2 : Dialect.MYSQL;
        String prefix = prefixRaw == null ? "xrsearch_" : prefixRaw.trim();
        // 表名会直接拼进 DDL/DML，必须限制为安全标识符；配置写错时回退默认值。
        if (!prefix.matches("[A-Za-z_][A-Za-z0-9_]{0,31}")) {
            logger.warning("mysql-prefix 不合法，已回退为 xrsearch_：" + prefixRaw);
            prefix = "xrsearch_";
        }
        this.table = prefix + "loot";
        this.h2File = h2File;
        this.mysqlHost = mysqlHost;
        this.mysqlPort = mysqlPort;
        this.mysqlDatabase = mysqlDatabase;
        this.mysqlUsername = mysqlUsername;
        this.mysqlPassword = mysqlPassword;
        this.mysqlSsl = mysqlSsl;
        String timezone = mysqlServerTimezone == null ? "" : mysqlServerTimezone.trim();
        this.mysqlServerTimezone = timezone.matches("[A-Za-z0-9_+\\-/]{1,64}") ? timezone : "Asia/Shanghai";
        this.overrideUrl = overrideUrl;
        this.poolSize = Math.min(16, Math.max(1, configuredPoolSize));
        this.permits = new Semaphore(poolSize, true);
        if (overrideUrl != null) {
            this.url = overrideUrl;
            this.username = overrideUser;
            this.password = overridePassword;
        }
    }

    public boolean isAvailable() {
        return available;
    }

    public String failureReason() {
        return failureReason;
    }

    @Override
    public void init() {
        closed = false;
        failureReason = null;
        boolean h2 = dialect == Dialect.H2;
        File databaseFile = null;
        if (overrideUrl != null) {
            // 测试入口已经设置了 url/username/password，不解析磁盘路径。
        } else if (h2) {
            databaseFile = resolveH2File(h2File);
            File parent = databaseFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                logger.warning("无法创建 H2 数据目录：" + parent.getAbsolutePath());
            }
            // TRACE_LEVEL_FILE=0：H2 默认在异常时生成 xrsearch.trace.db，
            // 会一直留在插件目录里且不易察觉；sqlite/mv 文件已够用，异常本身仍会以
            // SQLException 抛到日志，所以直接关掉 trace 文件写入，保持插件目录干净。
            url = "jdbc:h2:file:" + databaseFile.getAbsolutePath().replace('\\', '/')
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE"
                    + ";DB_CLOSE_DELAY=-1;TRACE_LEVEL_FILE=0";
            username = "sa";
            password = "";
        } else {
            // autoReconnect 已被 MySQL 驱动标记为不安全并会掩盖事务状态；改由连接池
            // 取连接前 isValid 校验 + 失效丢弃重连来保证可用性。
            url = buildMysqlUrl(mysqlHost, mysqlPort, mysqlDatabase, mysqlSsl, mysqlServerTimezone);
            username = mysqlUsername;
            password = mysqlPassword;
        }

        if (!loadDriver()) {
            if (failureReason == null) {
                failureReason = "未找到 " + (h2 ? "H2" : "MySQL") + " 驱动";
            }
            logger.warning(failureReason + "，将退回 YAML 存储。");
            return;
        }

        boolean fresh = h2 && overrideUrl == null && databaseFile != null
                && !new File(databaseFile.getAbsolutePath() + ".mv.db").exists()
                && !new File(databaseFile.getAbsolutePath() + ".h2.db").exists();

        Connection connection = null;
        try {
            connection = open(false);
            createTable(connection);
            available = true;
            startFlushTimer();
            if (h2) {
                logger.info("H2 存储已就绪：" + (databaseFile != null
                        ? databaseFile.getAbsolutePath() + ".mv.db" : url));
            } else {
                logger.info("MySQL 存储已连接：" + mysqlHost + ":" + mysqlPort
                        + "/" + mysqlDatabase);
            }
            if (fresh) {
                migrateFromYaml(connection, new File(dataFolder, "data.yml"), false);
            }
        } catch (Throwable exception) {
            failureReason = safeMessage(exception);
            logger.warning((h2 ? "H2" : "MySQL") + " 初始化失败（" + failureReason
                    + "），将退回 YAML 存储。");
            available = false;
        } finally {
            closeQuietly(connection);
        }
    }

    /** 拼装 MySQL JDBC URL；抽成纯函数便于测试时区配置且不会包含 autoReconnect。 */
    static String buildMysqlUrl(String host, int port, String database, boolean ssl, String timezone) {
        return "jdbc:mysql://" + host + ":" + port + "/" + database
                + "?useSSL=" + ssl
                + "&useUnicode=true&characterEncoding=utf8&serverTimezone=" + timezone
                + "&allowPublicKeyRetrieval=true&connectTimeout=5000&socketTimeout=30000&tcpKeepAlive=true";
    }

    private File resolveH2File(String configured) {
        String text = configured == null || configured.trim().isEmpty() ? "xrsearch" : configured.trim();
        File file = new File(text);
        if (!file.isAbsolute()) {
            file = new File(dataFolder, text);
        }
        return file;
    }

    private boolean loadDriver() {
        if (overrideUrl != null) {
            // 测试环境：驱动由 Maven test 作用域提供并已注册到 DriverManager。
            try {
                driver = java.sql.DriverManager.getDriver(overrideUrl);
                return driver != null;
            } catch (Throwable failure) {
                failureReason = "测试 JDBC 驱动不可用：" + safeMessage(failure);
                return false;
            }
        }
        String resource;
        String fileName;
        String className;
        if (dialect == Dialect.H2) {
            resource = "lib/h2.jar";
            fileName = "h2-2.2.224.jar";
            className = "org.h2.Driver";
        } else {
            resource = "lib/mysql-connector-j-8.0.33.jar";
            fileName = "mysql-connector-j-8.0.33.jar";
            className = "com.mysql.cj.jdbc.Driver";
        }
        JdbcDriverLoader candidate = new JdbcDriverLoader(plugin, resource, fileName, className);
        try {
            driver = candidate.load();
            driverLoader = candidate;
            logger.info("已加载隔离 JDBC 驱动：" + className + "（" + fileName + "）");
            return true;
        } catch (Throwable failure) {
            candidate.close();
            failureReason = "驱动加载失败：" + safeMessage(failure);
            logger.warning("加载 " + (dialect == Dialect.H2 ? "H2" : "MySQL")
                    + " 驱动失败：" + safeMessage(failure));
            return false;
        }
    }

    private void createTable(Connection connection) throws SQLException {
        Statement statement = timed(connection.createStatement());
        try {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + table + " ("
                    + "uuid VARCHAR(36) NOT NULL, "
                    + "point_key VARCHAR(255) NOT NULL, "
                    + "loot_time BIGINT NOT NULL, "
                    + "PRIMARY KEY (uuid, point_key))");
            if (dialect == Dialect.H2) {
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_" + table + "_time ON " + table + " (loot_time)");
            } else {
                try {
                    statement.executeUpdate("CREATE INDEX idx_" + table + "_time ON " + table + " (loot_time)");
                } catch (SQLException indexFailure) {
                    // MySQL 重复索引常见 SQLState 42S21/42000；其它错误必须可追踪。
                    String state = indexFailure.getSQLState();
                    if (!"42S21".equals(state) && !"42000".equals(state)) {
                        logger.warning("创建冷却表索引失败（不影响读写）: "
                                + safeMessage(indexFailure));
                    }
                }
            }
        } finally {
            statement.close();
        }
    }

    /**
     * 显式把 data.yml 合并到当前 SQL 库。
     * 用于“数据库恢复后从 YAML 降级数据回迁”；merge=true 时同键以 YAML 的较新时间覆盖。
     *
     * @return 导入的记录数；存储不可用/文件不存在/失败返回 -1
     */
    public int importFromYaml(File legacy) {
        if (!available || legacy == null || !legacy.isFile()) {
            return -1;
        }
        Connection connection = null;
        try {
            connection = open();
            return migrateFromYaml(connection, legacy, true);
        } catch (Throwable exception) {
            warnStorage("从 data.yml 合并冷却记录失败", exception);
            return -1;
        } finally {
            closeQuietly(connection);
        }
    }

    /** 第一次创建 H2 数据库时把旧版 data.yml 迁入；返回导入条数，失败抛给调用方记录。 */
    private int migrateFromYaml(Connection connection, File legacy, boolean merge) throws SQLException {
        if (legacy == null || !legacy.isFile()) {
            return 0;
        }
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(legacy);
        ConfigurationSection players = configuration.getConfigurationSection("players");
        if (players == null) {
            return 0;
        }
        int count = 0;
        PreparedStatement statement = null;
        try {
            String sql;
            if (dialect == Dialect.H2) {
                sql = merge
                        ? "MERGE INTO " + table + " (uuid, point_key, loot_time) KEY (uuid, point_key) VALUES (?, ?, ?)"
                        : "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?)";
            } else {
                sql = merge
                        ? "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?) "
                                + "ON DUPLICATE KEY UPDATE loot_time = VALUES(loot_time)"
                        : "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?)";
            }
            statement = timed(connection.prepareStatement(sql));
            for (String uuidText : players.getKeys(false)) {
                UUID uuid;
                try {
                    uuid = UUID.fromString(uuidText);
                } catch (Throwable ignored) {
                    continue;
                }
                ConfigurationSection records = players.getConfigurationSection(uuidText);
                if (records == null) {
                    continue;
                }
                Map<String, Long> recordsMap = YamlStorage.readRecords(records);
                for (Map.Entry<String, Long> record : recordsMap.entrySet()) {
                    statement.setString(1, uuid.toString());
                    // readRecords 已处理旧版点号嵌套和新版 %2E 编码，迁移后 key 与运行时一致。
                    statement.setString(2, record.getKey());
                    statement.setLong(3, record.getValue());
                    statement.addBatch();
                    count++;
                }
            }
            statement.executeBatch();
            logger.info("已从 data.yml " + (merge ? "合并" : "迁移") + " " + count + " 条冷却记录到 "
                    + (dialect == Dialect.H2 ? "H2" : "MySQL") + "。");
            return count;
        } finally {
            closeQuietly(statement);
        }
    }

    /**
     * 同步路径取连接。主线程/区域线程拿不到空闲连接时用 tryAcquire(0, SECONDS) 快速失败，
     * 由上层回退 FallbackCooldownStore，绝不能在玩家线程等待 5 秒；
     * 后台异步/关服刷盘线程可以短暂等待连接池归还。
     */
    private Connection open() throws SQLException {
        return open(isServerThread());
    }

    private Connection open(boolean fastFail) throws SQLException {
        if (closed) {
            throw new SQLException("存储已关闭");
        }
        // 同时借出的连接数必须有上限：只限制空闲池大小挡不住瞬时并发新建连接。
        boolean acquired;
        try {
            acquired = fastFail
                    ? permits.tryAcquire(0, TimeUnit.SECONDS)
                    : permits.tryAcquire(5L, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            // 调用方可能是主线程/区域线程；InterruptedException 抛出时中断标记已被清除，
            // 不要重新设置，否则会污染共享线程的后续任务。本次请求按存储失败处理。
            Thread.interrupted();
            throw new SQLException("等待数据库连接被中断", exception);
        }
        if (!acquired) {
            throw new SQLException("数据库连接池繁忙（上限 " + poolSize + "）");
        }
        boolean success = false;
        try {
            // H2 也复用连接：默认单文件库每次冷却查询都新建连接会明显放大主线程开销。
            synchronized (pool) {
                while (!pool.isEmpty()) {
                    Connection pooled = pool.removeFirst();
                    try {
                        if (pooled.isClosed()) {
                            closePhysical(pooled);
                            continue;
                        }
                        // 关闭 autoReconnect 后必须在取连接前校验：MySQL 每次都做轻量 ping，
                        // 失效则关闭丢弃并继续取下一条，池空时在下方新建连接完成重连。
                        // H2 是进程内连接，只需上面的 isClosed 判断，避免无谓开销。
                        if (dialect == Dialect.H2 || pooled.isValid(1)) {
                            success = true;
                            return pooled;
                        }
                    } catch (SQLException ignored) {
                        // 失效连接直接丢弃
                    }
                    closePhysical(pooled);
                }
            }
            Driver activeDriver = driver;
            if (activeDriver == null) {
                throw new SQLException("JDBC 驱动尚未加载");
            }
            Properties properties = new Properties();
            if (username != null) {
                properties.setProperty("user", username);
            }
            if (password != null) {
                properties.setProperty("password", password);
            }
            Connection created = activeDriver.connect(url, properties);
            if (created == null) {
                throw new SQLException("JDBC 驱动不接受当前连接地址");
            }
            success = true;
            return created;
        } finally {
            if (!success) {
                permits.release();
            }
        }
    }

    /** 服务器主线程/区域线程判定：只用于选择非阻塞取连接路径，不改变异步语义。 */
    private static boolean isServerThread() {
        try {
            if (Bukkit.getServer() != null && Bukkit.isPrimaryThread()) {
                return true;
            }
        } catch (Throwable ignored) {
            // 纯 JVM 测试没有服务端实例，按后台线程处理。
        }
        String name = Thread.currentThread().getName();
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.contains("server thread") || lower.contains("region") || lower.contains("folia");
    }

    private void startFlushTimer() {
        if (flushTimer != null) {
            return;
        }
        try {
            flushTimer = Scheduler.runTimerAsync(new Runnable() {
                @Override
                public void run() {
                    if (!pendingWrites.isEmpty()) {
                        requestFlush();
                    }
                }
            }, FLUSH_INTERVAL_MILLIS, FLUSH_INTERVAL_MILLIS);
        } catch (Throwable ignored) {
            // 无调度器环境（纯 JVM 单元测试）由写满批次 / close 同步刷盘兜底。
            flushTimer = null;
        }
    }

    private static String pendingKey(UUID uuid, String pointKey) {
        return uuid.toString() + '\u0000' + pointKey;
    }

    private void notifyCallback(Consumer<Boolean> callback, boolean ok) {
        if (callback == null) {
            return;
        }
        try {
            callback.accept(ok);
        } catch (Throwable ignored) {
            // 回调失败不能影响队列继续处理其它写入。
        }
    }

    private void notifyAsyncFalse(final Consumer<Boolean> callback) {
        if (callback == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                notifyCallback(callback, false);
            }
        };
        try {
            Scheduler.runAsync(task);
        } catch (Throwable ignored) {
            notifyCallback(callback, false);
        }
    }

    /** 入队后请求后台刷盘；满 100 条或 1 秒定时任务都会触发。 */
    private void requestFlush() {
        if (pendingWrites.isEmpty() || closed) {
            return;
        }
        if (!flushTaskScheduled.compareAndSet(false, true)) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                flushTaskScheduled.set(false);
                flushPendingBatch();
            }
        };
        try {
            Scheduler.runAsync(task);
        } catch (Throwable failure) {
            flushTaskScheduled.set(false);
        }
    }

    @Override
    public void getLastLootAsync(final UUID uuid, final String pointKey, final Consumer<Long> callback) {
        if (callback == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                long value;
                if (uuid == null || pointKey == null || !available) {
                    value = Storage.ERROR;
                } else {
                    value = readLastLoot(uuid, pointKey, true);
                }
                try {
                    callback.accept(value);
                } catch (Throwable ignored) {
                    // 回调异常不影响异步线程
                }
            }
        };
        try {
            Scheduler.runAsync(task);
        } catch (Throwable failure) {
            task.run();
        }
    }

    @Override
    public void setLastLootAsync(UUID uuid, String pointKey, long time, Consumer<Boolean> callback) {
        if (uuid == null || pointKey == null || !available || closed) {
            notifyAsyncFalse(callback);
            return;
        }
        if (flushTimer == null) {
            startFlushTimer();
        }
        pendingWrites.add(new PendingWrite(uuid, pointKey, time, callback));
        pendingLatest.put(pendingKey(uuid, pointKey), Long.valueOf(time));
        if (pendingWrites.size() >= BATCH_SIZE) {
            requestFlush();
        }
    }

    /** 后台批量刷盘：每次最多取 100 条，批内按 uuid+pointKey 合并为最后一次写入后 addBatch/executeBatch。 */
    private void flushPendingBatch() {
        synchronized (flushMonitor) {
            drainPendingWrites();
        }
    }

    /** 同步刷盘（关服用）：与后台刷盘共用 flushMonitor，确保不会漏掉正在执行的批次。 */
    public void flushPendingWrites() {
        synchronized (flushMonitor) {
            while (!pendingWrites.isEmpty()) {
                drainPendingWrites();
            }
        }
    }

    private void drainPendingWrites() {
        while (true) {
            List<PendingWrite> chunk = new ArrayList<PendingWrite>(BATCH_SIZE);
            while (chunk.size() < BATCH_SIZE) {
                PendingWrite write = pendingWrites.poll();
                if (write == null) {
                    break;
                }
                chunk.add(write);
            }
            if (chunk.isEmpty()) {
                return;
            }
            executeWriteBatch(chunk);
        }
    }

    private void executeWriteBatch(List<PendingWrite> chunk) {
        LinkedHashMap<String, MergedWrite> merged = new LinkedHashMap<String, MergedWrite>();
        for (PendingWrite write : chunk) {
            String key = pendingKey(write.uuid, write.pointKey);
            MergedWrite item = merged.get(key);
            if (item == null) {
                item = new MergedWrite(write.uuid, write.pointKey);
                merged.put(key, item);
            }
            // 队列按时间顺序入队，同一键保留最后一次写入（1 秒内多次 markLooted 只产生一次 MERGE）。
            item.time = write.time;
            if (write.callback != null) {
                item.callbacks.add(write.callback);
            }
        }
        boolean ok = false;
        Connection connection = null;
        PreparedStatement statement = null;
        try {
            if (available && !closed) {
                connection = open(false);
                String sql = dialect == Dialect.H2
                        ? "MERGE INTO " + table + " (uuid, point_key, loot_time) KEY (uuid, point_key) VALUES (?, ?, ?)"
                        : "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?) "
                                + "ON DUPLICATE KEY UPDATE loot_time = VALUES(loot_time)";
                statement = timed(connection.prepareStatement(sql));
                for (MergedWrite item : merged.values()) {
                    statement.setString(1, item.uuid.toString());
                    statement.setString(2, item.pointKey);
                    statement.setLong(3, item.time);
                    statement.addBatch();
                }
                statement.executeBatch();
                batchFlushCount.incrementAndGet();
                ok = true;
            }
        } catch (Throwable exception) {
            warnStorage("批量写入 " + dialect + " 冷却记录失败", exception);
            discard(connection);
            connection = null;
        } finally {
            closeQuietly(statement);
            closeQuietly(connection);
        }
        for (Map.Entry<String, MergedWrite> entry : merged.entrySet()) {
            MergedWrite item = entry.getValue();
            // 仅当没有更新的同键写入覆盖时才移除内存覆盖值，避免吞掉后入队的写。
            pendingLatest.remove(entry.getKey(), Long.valueOf(item.time));
            for (Consumer<Boolean> callback : item.callbacks) {
                notifyCallback(callback, ok);
            }
        }
    }

    @Override
    public void save() {
        // SQL 写入进入合并队列后由 1 秒定时任务/批量阈值异步提交；自动保存只负责提醒刷盘。
        requestFlush();
    }

    @Override
    public synchronized void close() {
        Scheduler.TaskHandle timer = flushTimer;
        flushTimer = null;
        if (timer != null) {
            try {
                timer.cancel();
            } catch (Throwable ignored) {
                // 定时器可能已自然结束
            }
        }
        // 关服前必须同步把合并队列里的最后一批写入落库，不能丢冷却。
        flushPendingWrites();
        // H2 默认 DB_CLOSE_DELAY=-1 会把数据库引擎留在 JVM 里；插件 /reload 或
        // disable→enable 时新驱动 ClassLoader 会拿不到同一文件的锁。关服前显式
        // SHUTDOWN，确保文件锁和后台线程都被释放。
        shutdownH2();
        if (closed) {
            return;
        }
        closed = true;
        available = false;
        synchronized (pool) {
            for (Connection connection : pool) {
                closePhysical(connection);
            }
            pool.clear();
        }
        driver = null;
        JdbcDriverLoader loader = driverLoader;
        driverLoader = null;
        if (loader != null) {
            loader.close();
        }
    }

    @Override
    public boolean isCooldownAsync() {
        return true;
    }

    @Override
    public long getLastLoot(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null || !available) {
            return Storage.ERROR;
        }
        return readLastLoot(uuid, pointKey, false);
    }

    /** 读取冷却；blocking 仅用于后台/启动线程，主线程快速失败并交给调用方兜底。 */
    private long readLastLoot(UUID uuid, String pointKey, boolean blocking) {
        Connection connection = null;
        PreparedStatement statement = null;
        ResultSet resultSet = null;
        boolean failed = false;
        long value = 0L;
        try {
            connection = blocking ? open(false) : open();
            statement = timed(connection.prepareStatement(
                    "SELECT loot_time FROM " + table + " WHERE uuid = ? AND point_key = ?"));
            statement.setString(1, uuid.toString());
            statement.setString(2, pointKey);
            resultSet = statement.executeQuery();
            if (resultSet.next()) {
                value = resultSet.getLong(1);
            }
        } catch (Throwable exception) {
            // 冷却查询失败不能静默：否则玩家会反复绕过冷却，且服主看不到原因。
            failed = true;
            warnStorage("读取冷却记录失败", exception);
            discard(connection);
            connection = null;
        } finally {
            closeQuietly(resultSet);
            closeQuietly(statement);
            closeQuietly(connection);
        }
        // 查询成功但没有记录是正常状态，必须返回 0；只有真正的读取异常才返回 ERROR。
        long result = failed ? Storage.ERROR : value;
        Long pending = pendingLatest.get(pendingKey(uuid, pointKey));
        if (pending != null) {
            if (result == Storage.ERROR || pending.longValue() > result) {
                result = pending.longValue();
            }
        }
        return result;
    }

    @Override
    public boolean setLastLoot(UUID uuid, String pointKey, long time) {
        if (uuid == null || pointKey == null || !available) {
            return false;
        }
        Connection connection = null;
        PreparedStatement statement = null;
        try {
            connection = open();
            if (dialect == Dialect.H2) {
                statement = timed(connection.prepareStatement("MERGE INTO " + table
                        + " (uuid, point_key, loot_time) KEY (uuid, point_key) VALUES (?, ?, ?)"));
            } else {
                statement = timed(connection.prepareStatement("INSERT INTO " + table
                        + " (uuid, point_key, loot_time) VALUES (?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE loot_time = VALUES(loot_time)"));
            }
            statement.setString(1, uuid.toString());
            statement.setString(2, pointKey);
            statement.setLong(3, time);
            statement.executeUpdate();
            return true;
        } catch (Throwable exception) {
            warnStorage("写入 " + dialect + " 冷却记录失败", exception);
            discard(connection);
            connection = null;
            return false;
        } finally {
            closeQuietly(statement);
            closeQuietly(connection);
        }
    }

    @Override
    public void remove(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null || !available) {
            return;
        }
        synchronized (flushMonitor) {
            prunePending(uuid, java.util.Collections.singleton(pointKey), false);
            Connection connection = null;
            PreparedStatement statement = null;
            try {
                connection = open();
                statement = timed(connection.prepareStatement(
                        "DELETE FROM " + table + " WHERE uuid = ? AND point_key = ?"));
                statement.setString(1, uuid.toString());
                statement.setString(2, pointKey);
                statement.executeUpdate();
            } catch (Throwable exception) {
                // 删除失败会让 /xrs reset 看起来成功、实际仍冷却，必须留下可诊断日志。
                warnStorage("删除冷却记录失败", exception);
                discard(connection);
                connection = null;
            } finally {
                closeQuietly(statement);
                closeQuietly(connection);
            }
        }
    }

    @Override
    public int remove(UUID uuid, Collection<String> pointKeys) {
        if (uuid == null || !available || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        synchronized (flushMonitor) {
            prunePending(uuid, pointKeys, false);
            return deleteInChunks(uuid, pointKeys, false);
        }
    }

    @Override
    public int removePoints(Collection<String> pointKeys) {
        if (!available || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        synchronized (flushMonitor) {
            prunePending(null, pointKeys, true);
            return deleteInChunks(null, pointKeys, true);
        }
    }

    /** 删除/重置前丢弃仍在队列中的旧写入，防止后台批量刷盘把已清除的冷却又写回来。 */
    private void prunePending(UUID uuid, Collection<String> pointKeys, boolean allPlayers) {
        if (pendingWrites.isEmpty() && pendingLatest.isEmpty()) {
            return;
        }
        final Set<String> keys = new HashSet<String>();
        if (pointKeys != null) {
            for (String key : pointKeys) {
                if (key != null) {
                    keys.add(key);
                }
            }
        }
        if (!allPlayers && keys.isEmpty()) {
            return;
        }
        for (PendingWrite write : pendingWrites) {
            if ((allPlayers || (uuid != null && uuid.equals(write.uuid)))
                    && keys.contains(write.pointKey)) {
                if (pendingWrites.remove(write)) {
                    pendingLatest.remove(pendingKey(write.uuid, write.pointKey),
                            Long.valueOf(write.time));
                    notifyCallback(write.callback, true);
                }
            }
        }
        if (allPlayers) {
            for (String key : new ArrayList<String>(pendingLatest.keySet())) {
                int sep = key.indexOf('\u0000');
                if (sep > 0 && keys.contains(key.substring(sep + 1))) {
                    pendingLatest.remove(key);
                }
            }
        } else if (uuid != null) {
            for (String key : keys) {
                pendingLatest.remove(pendingKey(uuid, key));
            }
        }
    }

    /**
     * 分块 DELETE ... IN (...)，避免 1 万个点位产生 1 万次 JDBC 往返。
     * 每批 400 个键，远低于 MySQL/H2 的参数上限；重复键先去重，计数才准确。
     */
    private int deleteInChunks(UUID uuid, Collection<String> pointKeys, boolean allPlayers) {
        if (!available || pointKeys == null || pointKeys.isEmpty()) {
            return 0;
        }
        Set<String> keys = new HashSet<String>();
        for (String key : pointKeys) {
            if (key != null && keys.size() < 100000) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return 0;
        }
        Connection connection = null;
        int count = 0;
        try {
            connection = open();
            List<String> list = new ArrayList<String>(keys);
            for (int start = 0; start < list.size(); start += 400) {
                int end = Math.min(list.size(), start + 400);
                List<String> batch = list.subList(start, end);
                StringBuilder sql = new StringBuilder("DELETE FROM ").append(table).append(" WHERE ");
                if (!allPlayers) {
                    sql.append("uuid = ? AND ");
                }
                sql.append("point_key IN (");
                for (int index = 0; index < batch.size(); index++) {
                    if (index > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                }
                sql.append(')');
                PreparedStatement delete = null;
                try {
                    delete = timed(connection.prepareStatement(sql.toString()));
                    int parameter = 1;
                    if (!allPlayers) {
                        delete.setString(parameter++, uuid.toString());
                    }
                    for (int index = 0; index < batch.size(); index++) {
                        delete.setString(parameter++, batch.get(index));
                    }
                    count += delete.executeUpdate();
                } finally {
                    closeQuietly(delete);
                }
            }
            return count;
        } catch (Throwable exception) {
            warnStorage("批量删除冷却记录失败", exception);
            discard(connection);
            connection = null;
            // 已经提交的批次不能当作没删；返回实际删除数，调用方提示才不会完全失真。
            return count;
        } finally {
            closeQuietly(connection);
        }
    }

    @Override
    public int clearAll() {
        if (!available) {
            return 0;
        }
        synchronized (flushMonitor) {
            while (true) {
                PendingWrite write = pendingWrites.poll();
                if (write == null) {
                    break;
                }
                pendingLatest.remove(pendingKey(write.uuid, write.pointKey), Long.valueOf(write.time));
                notifyCallback(write.callback, true);
            }
            pendingLatest.clear();
            Connection connection = null;
            Statement statement = null;
            try {
                connection = open();
                statement = timed(connection.createStatement());
                // DELETE 会返回精确条数；TRUNCATE 在部分数据库里不返回行数，还会隐式提交。
                return statement.executeUpdate("DELETE FROM " + table);
            } catch (Throwable exception) {
                warnStorage("清空冷却表失败", exception);
                discard(connection);
                connection = null;
                return 0;
            } finally {
                closeQuietly(statement);
                closeQuietly(connection);
            }
        }
    }

    @Override
    public int clean(long before, Collection<String> preserveKeys) {
        if (!available) {
            return 0;
        }
        synchronized (flushMonitor) {
        Set<String> preserve = preserveKeys == null
                ? java.util.Collections.<String>emptySet() : new HashSet<String>(preserveKeys);
        Connection connection = null;
        PreparedStatement keysStatement = null;
        ResultSet resultSet = null;
        int count = 0;
        try {
            connection = open();
            // 先找出仍然有“早于 before”记录的键，再排除永久/超长冷却点位。
            // 不对每条记录单独 DELETE：十万条记录会产生十万次往返。
            Set<String> candidates = new HashSet<String>();
            keysStatement = timed(connection.prepareStatement(
                    "SELECT DISTINCT point_key FROM " + table + " WHERE loot_time < ?"));
            keysStatement.setLong(1, before);
            resultSet = keysStatement.executeQuery();
            while (resultSet.next()) {
                String key = resultSet.getString(1);
                if (key != null && !preserve.contains(key)) {
                    candidates.add(key);
                }
            }
            // 先关闭游标再执行 DELETE：MySQL 在未读完结果集时复用同一连接执行写语句
            // 可能报 "Commands out of sync"，即使默认驱动通常会缓冲结果集。
            closeQuietly(resultSet);
            resultSet = null;
            closeQuietly(keysStatement);
            keysStatement = null;
            if (candidates.isEmpty()) {
                return 0;
            }
            List<String> keys = new ArrayList<String>(candidates);
            // 每批 400 个键，远低于 MySQL/H2 的参数上限，同时保持 SQL 长度可控。
            for (int start = 0; start < keys.size(); start += 400) {
                int end = Math.min(keys.size(), start + 400);
                List<String> batch = keys.subList(start, end);
                StringBuilder sql = new StringBuilder("DELETE FROM ").append(table)
                        .append(" WHERE loot_time < ? AND point_key IN (");
                for (int index = 0; index < batch.size(); index++) {
                    if (index > 0) {
                        sql.append(',');
                    }
                    sql.append('?');
                }
                sql.append(')');
                PreparedStatement delete = null;
                try {
                    delete = timed(connection.prepareStatement(sql.toString()));
                    delete.setLong(1, before);
                    for (int index = 0; index < batch.size(); index++) {
                        delete.setString(index + 2, batch.get(index));
                    }
                    count += delete.executeUpdate();
                } finally {
                    closeQuietly(delete);
                }
            }
            return count;
        } catch (Throwable exception) {
            warnStorage("清理过期冷却记录失败", exception);
            discard(connection);
            connection = null;
            return count;
        } finally {
            closeQuietly(resultSet);
            closeQuietly(keysStatement);
            closeQuietly(connection);
        }
        }
    }

    @Override
    public String name() {
        String base = dialect == Dialect.H2 ? "H2" : "MYSQL";
        return available ? base : base + "(不可用)";
    }

    /**
     * 单条 JDBC 语句的最长执行时间。
     * 冷却读写发生在玩家开箱/结束路径上，数据库网络卡死时不能让主线程无限等待；
     * 超时后按“存储失败”处理，冷却逻辑会失败关闭，避免玩家绕过冷却。
     */
    private static final int QUERY_TIMEOUT_SECONDS = 3;

    private static <T extends Statement> T timed(T statement) {
        if (statement != null) {
            try {
                statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
            } catch (SQLException ignored) {
                // 某些旧驱动不支持查询超时，保持默认行为。
            }
        }
        return statement;
    }

    private volatile long lastStorageWarningAt = 0L;

    private static String safeMessage(Throwable failure) {
        if (failure == null) {
            return "未知错误";
        }
        String message = failure.getMessage();
        return message == null || message.trim().isEmpty()
                ? failure.getClass().getSimpleName() : message;
    }

    private void warnStorage(String action, Throwable exception) {
        long now = System.currentTimeMillis();
        if (now - lastStorageWarningAt < 30000L) {
            return;
        }
        lastStorageWarningAt = now;
        logger.warning(action + ": " + exception.getMessage());
    }

    /** 查询失败后连接可能已半损坏，绝不能放回池里污染下一次请求。 */
    private void discard(Connection connection) {
        if (connection == null) {
            return;
        }
        synchronized (pool) {
        }
        closePhysical(connection);
        permits.release();
    }

    private void closeQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        boolean pooled = false;
        // 关服线程可能正在 close()：检查和放回必须在同一个 pool 锁内完成，
        // 否则连接会被放回一个已经清空/关闭的连接池，既泄漏物理连接又会留下死连接。
        synchronized (pool) {
            if (!closed && available && pool.size() < poolSize) {
                pool.addLast(connection);
                pooled = true;
            } else {
                }
        }
        if (!pooled) {
            closePhysical(connection);
        }
        permits.release();
    }

    /** 关闭 H2 引擎；失败只记录，不阻断连接池清理。 */
    private void shutdownH2() {
        if (dialect != Dialect.H2 || !available || driver == null) {
            return;
        }
        Connection connection = null;
        Statement statement = null;
        try {
            Properties properties = new Properties();
            if (username != null) {
                properties.setProperty("user", username);
            }
            if (password != null) {
                properties.setProperty("password", password);
            }
            connection = driver.connect(url, properties);
            if (connection != null) {
                statement = connection.createStatement();
                statement.execute("SHUTDOWN");
            }
        } catch (Throwable failure) {
            logger.warning("关闭 H2 数据库失败（文件锁可能保留到进程退出）: "
                    + safeMessage(failure));
        } finally {
            closeQuietly(statement);
            closePhysical(connection);
        }
    }

    private void closePhysical(Connection connection) {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
        }
    }

    private void closeQuietly(Statement statement) {
        if (statement != null) {
            try {
                statement.close();
            } catch (SQLException ignored) {
            }
        }
    }

    private void closeQuietly(ResultSet resultSet) {
        if (resultSet != null) {
            try {
                resultSet.close();
            } catch (SQLException ignored) {
            }
        }
    }
}
