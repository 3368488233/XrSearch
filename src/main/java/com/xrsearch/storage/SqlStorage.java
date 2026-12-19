package com.xrsearch.storage;

import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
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
    /** 本实例唯一标识，用于跨服占位审计；每次初始化生成即可。 */
    private final String instanceServerId = java.util.UUID.randomUUID().toString();
    private static final long RESERVATION_DEFAULT_TTL_MILLIS = 120000L;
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
    /** 有界写合并队列：固定容量，防止数据库长时间故障时内存无界增长；满时失败关闭。 */
    private static final int MAX_PENDING_WRITES = 100000;
    private final BlockingQueue<PendingWrite> pendingWrites =
            new ArrayBlockingQueue<PendingWrite>(MAX_PENDING_WRITES);
    /** 原子计数替代 ConcurrentLinkedQueue.size() 的 O(n) 扫描，并用于批次阈值与关闭等待。 */
    private final AtomicInteger pendingCount = new AtomicInteger();
    /** 尚未落库的最新写入覆盖值；有上限，超过后不再新增读取缓存，仍可通过重试/重新读取获取。 */
    private final ConcurrentHashMap<String, Long> pendingLatest =
            new ConcurrentHashMap<String, Long>();
    /** 失败批次持久化重试日志（简单 outbox），重启后由 init 重新入队。 */
    private final File outboxFile;
    private final ClaimJournal claimJournal;
    private final Object outboxLock = new Object();
    private final AtomicBoolean queueFullWarned = new AtomicBoolean(false);
    /** 同一时间只排一个刷盘任务，避免并发写各自触发无意义的后台任务。 */
    private final AtomicBoolean flushTaskScheduled = new AtomicBoolean(false);
    /** 批量刷盘与删除/关服串行，保证 reset 不会被晚到的队列写回覆盖。 */
    private final Object flushMonitor = new Object();
    private final AtomicInteger batchFlushCount = new AtomicInteger();
    private volatile Scheduler.TaskHandle flushTimer;
    private static final int BATCH_SIZE = 100;
    private static final long FLUSH_INTERVAL_MILLIS = 1000L;
    /** P0-01：所有 JDBC 读写只在专用执行器线程执行，与 Bukkit 异步池和主/区域线程隔离。 */
    private static final ExecutorService JDBC_EXECUTOR = Executors.newFixedThreadPool(2, new ThreadFactory() {
        private final AtomicInteger sequence = new AtomicInteger();
        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, "XrSearch-JDBC-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    });

    /**
     * 把 JDBC 任务投递到专用执行器。Bukkit/Folia 异步调度器只负责把“提交动作”送回非主线程，
     * 真正的 JDBC 永远发生在 XrSearch-JDBC-* 线程（测试手动驱动调度器时等待本任务完成）。
     */
    private static void runJdbcAsync(final Runnable task) {
        if (task == null) {
            return;
        }
        Scheduler.runAsync(new Runnable() {
            @Override
            public void run() {
                Future<?> future = JDBC_EXECUTOR.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            task.run();
                        } catch (Throwable t) {
                            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:141", t);
                            // 任务内部已按失败关闭处理；这里避免异常静默丢失线程池。
                        }
                    }
                });
                try {
                    future.get();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ignored) {
                    // 内部任务异常已在其自身逻辑中记录并回调失败。
                }
            }
        });
    }

    /** 测试/诊断：当前 JDBC 任务执行线程名，确认不在主线程或 Bukkit 异步池上。 */
    static boolean isJdbcExecutorThread() {
        return Thread.currentThread().getName().startsWith("XrSearch-JDBC-");
    }

    /**
     * 保证任何线程调用同步 Storage API 时 JDBC 仍然只发生在专用执行器上。
     * 主/区域线程直接失败关闭（不排队阻塞）；JDBC 执行器线程内直接执行；其它后台/测试线程等待执行结果。
     */
    private <T> T callJdbcBlocking(java.util.concurrent.Callable<T> work, T failureValue) {
        if (isJdbcExecutorThread()) {
            try {
                return work.call();
            } catch (Throwable failure) {
                warnStorage("执行 JDBC 任务失败", failure);
                return failureValue;
            }
        }
        if (isServerThread()) {
            return failureValue;
        }
        try {
            Future<T> future = JDBC_EXECUTOR.submit(work);
            return future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failureValue;
        } catch (Throwable failure) {
            if (failure instanceof ExecutionException && failure.getCause() != null) {
                warnStorage("执行 JDBC 任务失败", failure.getCause());
            } else {
                warnStorage("执行 JDBC 任务失败", failure);
            }
            return failureValue;
        }
    }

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
        this.outboxFile = new File(dataFolder, "sql-retry-outbox.log");
        this.claimJournal = new ClaimJournal(new File(dataFolder, "claims.journal"), logger);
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
        callJdbcBlocking(new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                initOnJdbc();
                return null;
            }
        }, null);
    }

    private void initOnJdbc() {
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
        if (available) {
            // 启动清理崩溃残留的已过期占位（宽限期 0）；未过期的按 TTL 继续保护。
            cleanupExpiredReservationsSync(System.currentTimeMillis(), 0L);
            recoverOutbox();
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
            resource = "lib/mysql-connector-j-8.4.0.jar";
            fileName = "mysql-connector-j-8.4.0.jar";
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
            // 跨服原子占位表：主键保证同一目标同一时刻只有一个 operation_id 能成功插入；
            // 过期记录由事务内先删后插接管，崩溃残留由启动清理（带宽限期）。
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + table + "_reservations ("
                    + "owner_uuid VARCHAR(36) NOT NULL, "
                    + "point_key VARCHAR(255) NOT NULL, "
                    + "operation_id VARCHAR(64) NOT NULL, "
                    + "server_id VARCHAR(128) NOT NULL, "
                    + "expires_at BIGINT NOT NULL, "
                    + "created_at BIGINT NOT NULL, "
                    + "PRIMARY KEY (owner_uuid, point_key))");
            // 迁移批次记录：同一批次与数据写入共用事务，用于幂等与审计。
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS " + table + "_migration_batches ("
                    + "batch_id VARCHAR(64) NOT NULL PRIMARY KEY, "
                    + "source VARCHAR(255) NOT NULL, "
                    + "imported INT NOT NULL, "
                    + "applied_at BIGINT NOT NULL)");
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
    private int importFromYamlOnJdbc(File legacy) {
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

    /**
     * 迁移 data.yml 到 SQL。整个过程在单个数据库事务中完成：
     * 同键只保留最大 loot_time（旧 YAML 不会覆盖数据库里较新的冷却），
     * 任一批次失败全量回滚，成功后在同一个事务中写迁移批次记录，重复执行结果幂等。
     * 返回处理的 YAML 记录条数（合并时包括未覆盖较新值的记录），失败抛出 SQLException。
     */
    private int migrateFromYaml(Connection connection, File legacy, boolean merge) throws SQLException {
        if (legacy == null || !legacy.isFile()) {
            return 0;
        }
        YamlConfiguration configuration = YamlConfiguration.loadConfiguration(legacy);
        ConfigurationSection players = configuration.getConfigurationSection("players");
        if (players == null) {
            return 0;
        }
        // 先把 YAML 完整解析进内存，解析期间不开启事务/不占用连接。
        LinkedHashMap<String, Long> rows = new LinkedHashMap<String, Long>();
        for (String uuidText : players.getKeys(false)) {
            UUID uuid;
            try {
                uuid = UUID.fromString(uuidText);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:506", t);
                continue;
            }
            ConfigurationSection records = players.getConfigurationSection(uuidText);
            if (records == null) {
                continue;
            }
            Map<String, Long> recordsMap = YamlStorage.readRecords(records);
            for (Map.Entry<String, Long> record : recordsMap.entrySet()) {
                rows.put(uuid.toString() + '\u0000' + record.getKey(), record.getValue());
            }
        }
        if (rows.isEmpty()) {
            return 0;
        }
        boolean oldAutoCommit = connection.getAutoCommit();
        PreparedStatement updateStatement = null;
        PreparedStatement insertStatement = null;
        PreparedStatement batchLog = null;
        boolean committed = false;
        try {
            connection.setAutoCommit(false);
            if (merge) {
                updateStatement = timed(connection.prepareStatement(
                        "UPDATE " + table + " SET loot_time = ? WHERE uuid = ? AND point_key = ? AND loot_time < ?"));
                insertStatement = timed(connection.prepareStatement(
                        "INSERT INTO " + table + " (uuid, point_key, loot_time) "
                                + "SELECT ?, ?, ? FROM (SELECT 1) AS x WHERE NOT EXISTS "
                                + "(SELECT 1 FROM " + table + " WHERE uuid = ? AND point_key = ?)"));
                for (Map.Entry<String, Long> entry : rows.entrySet()) {
                    String composite = entry.getKey();
                    int sep = composite.indexOf('\u0000');
                    String uuid = composite.substring(0, sep);
                    String key = composite.substring(sep + 1);
                    long time = entry.getValue().longValue();
                    updateStatement.setLong(1, time);
                    updateStatement.setString(2, uuid);
                    updateStatement.setString(3, key);
                    updateStatement.setLong(4, time);
                    updateStatement.addBatch();
                    insertStatement.setString(1, uuid);
                    insertStatement.setString(2, key);
                    insertStatement.setLong(3, time);
                    insertStatement.setString(4, uuid);
                    insertStatement.setString(5, key);
                    insertStatement.addBatch();
                }
                updateStatement.executeBatch();
                insertStatement.executeBatch();
            } else {
                insertStatement = timed(connection.prepareStatement(
                        "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?)"));
                for (Map.Entry<String, Long> entry : rows.entrySet()) {
                    String composite = entry.getKey();
                    int sep = composite.indexOf('\u0000');
                    insertStatement.setString(1, composite.substring(0, sep));
                    insertStatement.setString(2, composite.substring(sep + 1));
                    insertStatement.setLong(3, entry.getValue().longValue());
                    insertStatement.addBatch();
                }
                insertStatement.executeBatch();
            }
            batchLog = timed(connection.prepareStatement(
                    "INSERT INTO " + table + "_migration_batches (batch_id, source, imported, applied_at) VALUES (?, ?, ?, ?)"));
            batchLog.setString(1, java.util.UUID.randomUUID().toString());
            batchLog.setString(2, legacy.getName());
            batchLog.setInt(3, rows.size());
            batchLog.setLong(4, System.currentTimeMillis());
            batchLog.executeUpdate();
            connection.commit();
            committed = true;
            logger.info("已从 data.yml " + (merge ? "合并" : "迁移") + " " + rows.size() + " 条冷却记录到 "
                    + (dialect == Dialect.H2 ? "H2" : "MySQL") + "（事务已提交）。");
            return rows.size();
        } catch (SQLException exception) {
            try {
                connection.rollback();
            } catch (Throwable rollbackFailure) {
                logger.warning("迁移回滚失败: " + safeMessage(rollbackFailure));
            }
            throw exception;
        } catch (Throwable exception) {
            try {
                connection.rollback();
            } catch (Throwable rollbackFailure) {
                logger.warning("迁移回滚失败: " + safeMessage(rollbackFailure));
            }
            throw new SQLException("迁移失败: " + safeMessage(exception), exception);
        } finally {
            closeQuietly(updateStatement);
            closeQuietly(insertStatement);
            closeQuietly(batchLog);
            if (!committed) {
                // 事务失败时连接可能处于未知状态，标记丢弃，不能把带未回滚事务的连接还给池。
                try {
                    connection.rollback();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:602", t);
                    // 已回滚/连接断开
                }
            }
            try {
                connection.setAutoCommit(oldAutoCommit);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:608", t);
                // 连接将关闭
            }
        }
    }

    @Override
    public boolean supportsCrossServerReservations() {
        return true;
    }

    @Override
    public String serverId() {
        return instanceServerId;
    }

    /**
     * 原子占位（同步版本，仅供异步线程/测试调用）：事务内先清理该目标已过期占位再插入。
     * 主键 (owner_uuid, point_key) 保证并发时只有一个 operation_id 成功；失败一律返回 false。
     */
    private boolean tryReserveSyncOnJdbc(UUID owner, String pointKey, String serverId,
                                        String operationId, long now, long ttlMillis) {
        if (owner == null || pointKey == null || operationId == null || !available || closed) {
            return false;
        }
        long expiresAt = now + Math.max(1000L, ttlMillis);
        Connection connection = null;
        PreparedStatement deleteExpired = null;
        PreparedStatement insert = null;
        try {
            connection = open(false);
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                deleteExpired = timed(connection.prepareStatement(
                        "DELETE FROM " + table + "_reservations WHERE owner_uuid = ? AND point_key = ? AND expires_at <= ?"));
                deleteExpired.setString(1, owner.toString());
                deleteExpired.setString(2, pointKey);
                deleteExpired.setLong(3, now);
                deleteExpired.executeUpdate();
                insert = timed(connection.prepareStatement(
                        "INSERT INTO " + table + "_reservations "
                                + "(owner_uuid, point_key, operation_id, server_id, expires_at, created_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?)"));
                insert.setString(1, owner.toString());
                insert.setString(2, pointKey);
                insert.setString(3, operationId);
                insert.setString(4, serverId == null ? instanceServerId : serverId);
                insert.setLong(5, expiresAt);
                insert.setLong(6, now);
                insert.executeUpdate();
                connection.commit();
                return true;
            } catch (SQLException failure) {
                try {
                    connection.rollback();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:664", t);
                    // 连接可能已断开
                }
                // 主键冲突/并发锁等待超时都表示别的实例已占位，属于正常竞争失败。
                if (!isReservationConflict(failure)) {
                    warnStorage("跨服占位失败", failure);
                }
                return false;
            } finally {
                closeQuietly(deleteExpired);
                closeQuietly(insert);
                try {
                    connection.setAutoCommit(oldAutoCommit);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:677", t);
                    // 连接池归还时会替换失效连接
                }
            }
        } catch (Throwable failure) {
            warnStorage("跨服占位异常", failure);
            discard(connection);
            connection = null;
            return false;
        } finally {
            closeQuietly(connection);
        }
    }

    private static boolean isReservationConflict(SQLException failure) {
        String state = failure.getSQLState();
        int code = failure.getErrorCode();
        // H2: 23505 主键冲突 / 50200 锁超时 / 40001 死锁；MySQL: 23000 重复 / 1213 死锁
        return "23505".equals(state) || "50200".equals(state) || "40001".equals(state)
                || "23000".equals(state) || code == 1213 || code == 1062;
    }

    /** 释放 operationId 匹配的占位；同步版本供异步线程/测试使用。 */
    private boolean releaseReservationSyncOnJdbc(UUID owner, String pointKey, String operationId) {
        if (owner == null || pointKey == null || operationId == null || !available || closed) {
            return false;
        }
        Connection connection = null;
        PreparedStatement statement = null;
        try {
            connection = open(false);
            statement = timed(connection.prepareStatement(
                    "DELETE FROM " + table + "_reservations WHERE owner_uuid = ? AND point_key = ? AND operation_id = ?"));
            statement.setString(1, owner.toString());
            statement.setString(2, pointKey);
            statement.setString(3, operationId);
            return statement.executeUpdate() > 0;
        } catch (Throwable failure) {
            warnStorage("释放跨服占位失败", failure);
            discard(connection);
            connection = null;
            return false;
        } finally {
            closeQuietly(statement);
            closeQuietly(connection);
        }
    }

    /** 清理过期占位；graceMillis 内到期的记录先保留，避免清理正在结算中的占位。 */
    private int cleanupExpiredReservationsSyncOnJdbc(long now, long graceMillis) {
        if (!available || closed) {
            return 0;
        }
        Connection connection = null;
        PreparedStatement statement = null;
        try {
            connection = open(false);
            statement = timed(connection.prepareStatement(
                    "DELETE FROM " + table + "_reservations WHERE expires_at <= ?"));
            statement.setLong(1, now - Math.max(0L, graceMillis));
            return statement.executeUpdate();
        } catch (Throwable failure) {
            warnStorage("清理过期占位失败", failure);
            discard(connection);
            connection = null;
            return 0;
        } finally {
            closeQuietly(statement);
            closeQuietly(connection);
        }
    }

    @Override
    public void tryReserveAsync(final UUID owner, final String pointKey, final String serverId,
                                final String operationId, final long now, final long ttlMillis,
                                final Consumer<Boolean> callback) {
        if (callback == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                boolean granted = tryReserveSync(owner, pointKey, serverId, operationId, now, ttlMillis);
                try {
                    callback.accept(granted);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:762", t);
                    // 回调异常不影响异步线程
                }
            }
        };
        try {
            runJdbcAsync(task);
        } catch (Throwable failure) {
            callback.accept(false);
        }
    }

    @Override
    public void releaseReservationAsync(final UUID owner, final String pointKey, final String operationId) {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                releaseReservationSync(owner, pointKey, operationId);
            }
        };
        try {
            runJdbcAsync(task);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:784", t);
            // 释放失败不阻塞主流程：占位会按 TTL 自动过期
        }
    }

    @Override
    public void cleanupExpiredReservationsAsync(final long now, final long graceMillis) {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                cleanupExpiredReservationsSync(now, graceMillis);
            }
        };
        try {
            runJdbcAsync(task);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:799", t);
            // 启动期无调度器时由下一次启动清理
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
        // P0-01：服务器主线程/区域线程绝对不能触碰 JDBC（包括 driver.connect、isValid、
        // prepareStatement、execute*）。命令与搜刮热路径必须先在异步调度器执行。
        if (ServerThreads.isServerThread()) {
            throw new SQLException("禁止在服务器主线程/区域线程执行 JDBC（调用方必须先异步调度）");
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
            // 只把“出队”放在 pool 锁内；isValid() 可能触发 MySQL 网络 ping，必须在锁外执行，
            // 否则一个慢校验会阻塞所有健康连接归还/借出。
            while (true) {
                Connection pooled;
                synchronized (pool) {
                    pooled = pool.pollFirst();
                }
                if (pooled == null) {
                    break;
                }
                try {
                    if (!pooled.isClosed() && (dialect == Dialect.H2 || pooled.isValid(1))) {
                        success = true;
                        return pooled;
                    }
                } catch (SQLException ignored) {
                    // 失效连接直接丢弃
                }
                closePhysical(pooled);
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

    private static boolean isServerThread() {
        return ServerThreads.isServerThread();
    }

    private void startFlushTimer() {
        if (flushTimer != null) {
            return;
        }
        try {
            flushTimer = Scheduler.runTimerAsync(new Runnable() {
                @Override
                public void run() {
                    if (pendingCount.get() > 0) {
                        requestFlush();
                    }
                }
            }, FLUSH_INTERVAL_MILLIS, FLUSH_INTERVAL_MILLIS);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:901", t);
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
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:917", t);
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
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:934", t);
            notifyCallback(callback, false);
        }
    }

    /** 入队后请求后台刷盘；满 100 条或 1 秒定时任务都会触发。 */
    private void requestFlush() {
        if (pendingCount.get() <= 0 || closed) {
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
            runJdbcAsync(task);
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
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:977", t);
                    // 回调异常不影响异步线程
                }
            }
        };
        try {
            runJdbcAsync(task);
        } catch (Throwable failure) {
            // 异步调度失败时失败关闭：返回 ERROR，让冷却逻辑按存储故障处理，绝不在调用线程查库。
            try {
                callback.accept(Storage.ERROR);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:988", t);
                // 回调异常不影响调用方
            }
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
        PendingWrite pending = new PendingWrite(uuid, pointKey, time, callback);
        if (!pendingWrites.offer(pending)) {
            // 有界队列已满：失败关闭并交给上层内存兜底，不阻塞调用线程也不无限吃内存。
            if (queueFullWarned.compareAndSet(false, true)) {
                logger.warning("冷却写入队列已满（上限 " + MAX_PENDING_WRITES + "），新写入失败关闭并进入短期兜底。");
            }
            notifyAsyncFalse(callback);
            return;
        }
        pendingCount.incrementAndGet();
        if (pendingLatest.size() < MAX_PENDING_WRITES) {
            pendingLatest.put(pendingKey(uuid, pointKey), Long.valueOf(time));
        }
        if (pendingCount.get() >= BATCH_SIZE) {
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
    private void flushPendingWritesOnJdbc() {
        synchronized (flushMonitor) {
            while (pendingCount.get() > 0) {
                if (!drainPendingWrites()) {
                    // 数据库仍不可用：结束本轮同步等待，队列与 outbox 保留供下次重试。
                    break;
                }
            }
        }
    }

    /** @return 本轮是否全部批次成功（失败批次会保留重试并写入 outbox） */
    private boolean drainPendingWrites() {
        while (true) {
            List<PendingWrite> chunk = new ArrayList<PendingWrite>(BATCH_SIZE);
            while (chunk.size() < BATCH_SIZE) {
                PendingWrite write = pendingWrites.poll();
                if (write == null) {
                    break;
                }
                pendingCount.decrementAndGet();
                chunk.add(write);
            }
            if (chunk.isEmpty()) {
                return true;
            }
            if (!executeWriteBatch(chunk)) {
                return false;
            }
        }
    }

    private boolean executeWriteBatch(List<PendingWrite> chunk) {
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
        boolean oldAutoCommit = true;
        try {
            if (available && !closed) {
                connection = open(false);
                oldAutoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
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
                connection.commit();
                batchFlushCount.incrementAndGet();
                ok = true;
            }
        } catch (Throwable exception) {
            warnStorage("批量写入 " + dialect + " 冷却记录失败", exception);
            if (connection != null) {
                try {
                    connection.rollback();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1106", t);
                    // 连接可能已断开
                }
            }
            discard(connection);
            connection = null;
        } finally {
            closeQuietly(statement);
            if (connection != null) {
                try {
                    connection.setAutoCommit(oldAutoCommit);
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1117", t);
                    // 归还前恢复失败时交由池校验
                }
            }
            closeQuietly(connection);
        }
        if (ok) {
            synchronized (outboxLock) {
                // 成功后同步刷新 outbox：仍有积压时重写当前队列内容，全部完成则删除。
                rewriteOutboxLocked();
            }
            for (Map.Entry<String, MergedWrite> entry : merged.entrySet()) {
                MergedWrite item = entry.getValue();
                // 仅当没有更新的同键写入覆盖时才移除内存覆盖值，避免吞掉后入队的写。
                pendingLatest.remove(entry.getKey(), Long.valueOf(item.time));
                for (Consumer<Boolean> callback : item.callbacks) {
                    notifyCallback(callback, true);
                }
            }
        } else {
            // 失败批次不能丢：重新入队并写 outbox 供重启恢复；回调保持未决，等真正落库后再返回。
            synchronized (outboxLock) {
                appendOutboxLocked(chunk);
            }
            for (PendingWrite write : chunk) {
                if (!pendingWrites.offer(write)) {
                    // 极端情况下队列已满，至少保留 outbox 持久化副本；写失败的调用方仍按失败关闭处理。
                    if (write.callback != null) {
                        notifyCallback(write.callback, false);
                    }
                } else {
                    pendingCount.incrementAndGet();
                }
            }
        }
        return ok;
    }

    /** 失败批次追加到 outbox 文件（每行 uuid、URL 编码键、时间）。调用方须持有 outboxLock。 */
    private void appendOutboxLocked(List<PendingWrite> chunk) {
        try {
            File parent = outboxFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                logger.warning("无法创建 SQL 重试 outbox 目录: " + parent.getAbsolutePath());
                return;
            }
            StringBuilder builder = new StringBuilder();
            for (PendingWrite write : chunk) {
                builder.append(write.uuid).append('\t')
                        .append(java.net.URLEncoder.encode(write.pointKey, "UTF-8")).append('\t')
                        .append(write.time).append('\n');
            }
            java.nio.file.Files.write(outboxFile.toPath(), builder.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable failure) {
            logger.warning("写入 SQL 重试 outbox 失败: " + failure.getMessage());
        }
    }

    /** 用当前队列快照重写 outbox；队列为空时删除文件。调用方须持有 outboxLock。 */
    private void rewriteOutboxLocked() {
        try {
            if (pendingCount.get() <= 0) {
                if (outboxFile.exists() && !outboxFile.delete()) {
                    outboxFile.deleteOnExit();
                }
                return;
            }
            StringBuilder builder = new StringBuilder();
            for (PendingWrite write : pendingWrites) {
                builder.append(write.uuid).append('\t')
                        .append(java.net.URLEncoder.encode(write.pointKey, "UTF-8")).append('\t')
                        .append(write.time).append('\n');
            }
            File parent = outboxFile.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                parent.mkdirs();
            }
            java.nio.file.Files.write(outboxFile.toPath(), builder.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable failure) {
            logger.warning("刷新 SQL 重试 outbox 失败: " + failure.getMessage());
        }
    }

    /** 重启恢复：读取上次失败批次 outbox 并重新入队（回调为空，仅恢复冷却数据）。 */
    private void recoverOutbox() {
        synchronized (outboxLock) {
            if (!outboxFile.isFile()) {
                return;
            }
            int recovered = 0;
            try {
                List<String> lines = java.nio.file.Files.readAllLines(outboxFile.toPath(),
                        java.nio.charset.StandardCharsets.UTF_8);
                for (String line : lines) {
                    if (line == null || line.trim().isEmpty()) {
                        continue;
                    }
                    String[] parts = line.split("\t");
                    if (parts.length != 3) {
                        continue;
                    }
                    UUID uuid;
                    long time;
                    try {
                        uuid = UUID.fromString(parts[0]);
                        time = Long.parseLong(parts[2]);
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1224", t);
                        continue;
                    }
                    String pointKey;
                    try {
                        pointKey = java.net.URLDecoder.decode(parts[1], "UTF-8");
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1230", t);
                        continue;
                    }
                    if (pendingWrites.offer(new PendingWrite(uuid, pointKey, time, null))) {
                        pendingCount.incrementAndGet();
                        if (pendingLatest.size() < MAX_PENDING_WRITES) {
                            pendingLatest.put(pendingKey(uuid, pointKey), Long.valueOf(time));
                        }
                        recovered++;
                    }
                }
                if (recovered > 0) {
                    logger.info("已从 outbox 恢复 " + recovered + " 条未落库冷却记录，稍后异步重试。");
                    requestFlush();
                } else if (!outboxFile.delete()) {
                    outboxFile.deleteOnExit();
                }
            } catch (Throwable failure) {
                logger.warning("读取 SQL 重试 outbox 失败: " + failure.getMessage());
            }
        }
    }

    @Override
    public void save() {
        // SQL 写入进入合并队列后由 1 秒定时任务/批量阈值异步提交；自动保存只负责提醒刷盘。
        requestFlush();
    }

    @Override
    public void beginClaimAsync(final String operationId, final UUID owner, final String pointKey,
                                final long lootTime, final double cost,
                                final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.begin(operationId, owner, pointKey, lootTime, cost));
            }
        }, callback);
    }

    @Override
    public void markClaimWithdrawingAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimWithdrawingAsync(operationId, Double.NaN, callback);
    }

    @Override
    public void markClaimWithdrawingAsync(final String operationId, final double balanceBefore,
                                          final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markWithdrawing(operationId, balanceBefore));
            }
        }, callback);
    }

    @Override
    public void markClaimPaidAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimStateAsync(operationId, ClaimJournal.State.PAID, callback);
    }

    @Override
    public void markClaimAwardedAsync(final String operationId, final Consumer<Boolean> callback) {
        markClaimStateAsync(operationId, ClaimJournal.State.AWARDED, callback);
    }

    @Override
    public void markClaimRefundingAsync(final String operationId, final double balanceBeforeRefund,
                                        final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefunding(operationId, balanceBeforeRefund));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryingAsync(final String operationId, final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefundRetrying(operationId));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryingAsync(final String operationId, final int expectedAttempt,
                                              final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefundRetrying(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryFailedAsync(final String operationId, final int expectedAttempt,
                                                 final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefundRetryFailed(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundRetryUnknownAsync(final String operationId, final int expectedAttempt,
                                                  final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefundRetryUnknown(operationId, expectedAttempt));
            }
        }, callback);
    }

    @Override
    public void markClaimRefundedAsync(final String operationId, final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.markRefunded(operationId));
            }
        }, callback);
    }

    private void markClaimStateAsync(final String operationId, final ClaimJournal.State state,
                                     final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.mark(operationId, state));
            }
        }, callback);
    }

    @Override
    public void commitClaimAsync(final String operationId, final long lootTime,
                                 final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.commit(operationId, lootTime));
            }
        }, callback);
    }

    @Override
    public void rollbackClaimAsync(final String operationId, final Consumer<Boolean> callback) {
        runClaimJournalTask(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                return Boolean.valueOf(claimJournal.rollback(operationId));
            }
        }, callback);
    }

    @Override
    public boolean beginClaimNow(final String operationId, final UUID owner, final String pointKey,
                                 final long lootTime, final double cost) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.begin(operationId, owner, pointKey, lootTime, cost);
    }

    @Override
    public boolean markClaimWithdrawingNow(final String operationId) {
        return markClaimWithdrawingNow(operationId, Double.NaN);
    }

    @Override
    public boolean markClaimWithdrawingNow(final String operationId, final double balanceBefore) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markWithdrawing(operationId, balanceBefore);
    }

    @Override
    public boolean markClaimPaidNow(final String operationId) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.mark(operationId, ClaimJournal.State.PAID);
    }

    @Override
    public boolean markClaimAwardedNow(final String operationId) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.mark(operationId, ClaimJournal.State.AWARDED);
    }

    @Override
    public boolean markClaimRefundingNow(final String operationId, final double balanceBeforeRefund) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefunding(operationId, balanceBeforeRefund);
    }

    @Override
    public boolean markClaimRefundRetryingNow(final String operationId) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefundRetrying(operationId);
    }

    @Override
    public boolean markClaimRefundRetryingNow(final String operationId, final int expectedAttempt) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefundRetrying(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundRetryFailedNow(final String operationId, final int expectedAttempt) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefundRetryFailed(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundRetryUnknownNow(final String operationId, final int expectedAttempt) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefundRetryUnknown(operationId, expectedAttempt);
    }

    @Override
    public boolean markClaimRefundedNow(final String operationId) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.markRefunded(operationId);
    }

    @Override
    public boolean commitClaimNow(final String operationId, final long lootTime) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.commit(operationId, lootTime);
    }

    @Override
    public boolean rollbackClaimNow(final String operationId) {
        if (isServerThread()) {
            return false;
        }
        return claimJournal.rollback(operationId);
    }

    @Override
    public java.util.List<ClaimJournal.ClaimRecord> pendingClaims() {
        if (isServerThread()) {
            return java.util.Collections.emptyList();
        }
        return claimJournal.pending();
    }

    private void runClaimJournalTask(final java.util.concurrent.Callable<Boolean> task,
                                     final Consumer<Boolean> callback) {
        try {
            runJdbcAsync(new Runnable() {
                @Override
                public void run() {
                    boolean ok;
                    try {
                        ok = Boolean.TRUE.equals(task.call());
                    } catch (Throwable failure) {
                        ok = false;
                    }
                    notifyCallback(callback, ok);
                }
            });
        } catch (Throwable failure) {
            notifyAsyncFalse(callback);
        }
    }

    /**
     * P0-03：SQL 原子结算。冷却写入、一次性点位标记（由 loot_time 表达）与跨服占位删除
     * 在同一 JDBC 事务内提交；任一步失败一律回滚，绝不出现“占位已删但冷却没写”。
     */
    @Override
    public void commitLootAsync(final UUID owner, final String pointKey, final long time,
                                final String operationId, final Consumer<Boolean> callback) {
        try {
            runJdbcAsync(new Runnable() {
                @Override
                public void run() {
                    boolean ok = commitLootSync(owner, pointKey, time, operationId);
                    notifyCallback(callback, ok);
                }
            });
        } catch (Throwable failure) {
            notifyAsyncFalse(callback);
        }
    }

    private boolean commitLootSync(UUID owner, String pointKey, long time, String operationId) {
        if (owner == null || pointKey == null || !available || closed) {
            return false;
        }
        synchronized (flushMonitor) {
            Connection connection = null;
            PreparedStatement statement = null;
            PreparedStatement delete = null;
            boolean oldAutoCommit = true;
            try {
                if (operationId != null) {
                    if (!claimJournal.begin(operationId, owner, pointKey, time, 0.0D)
                            || !claimJournal.mark(operationId, ClaimJournal.State.PAID)
                            || !claimJournal.mark(operationId, ClaimJournal.State.AWARDED)) {
                        return false;
                    }
                }
                connection = open(false);
                oldAutoCommit = connection.getAutoCommit();
                connection.setAutoCommit(false);
                String sql = dialect == Dialect.H2
                        ? "MERGE INTO " + table + " (uuid, point_key, loot_time) KEY (uuid, point_key) VALUES (?, ?, ?)"
                        : "INSERT INTO " + table + " (uuid, point_key, loot_time) VALUES (?, ?, ?) "
                                + "ON DUPLICATE KEY UPDATE loot_time = VALUES(loot_time)";
                statement = timed(connection.prepareStatement(sql));
                statement.setString(1, owner.toString());
                statement.setString(2, pointKey);
                statement.setLong(3, time);
                statement.executeUpdate();
                if (operationId != null) {
                    delete = timed(connection.prepareStatement(
                            "DELETE FROM " + table + "_reservations WHERE owner_uuid = ? AND point_key = ? AND operation_id = ?"));
                    delete.setString(1, owner.toString());
                    delete.setString(2, pointKey);
                    delete.setString(3, operationId);
                    delete.executeUpdate();
                }
                connection.commit();
                if (operationId != null) {
                    claimJournal.commit(operationId, time);
                }
                return true;
            } catch (Throwable failure) {
                warnStorage("原子提交冷却/占位失败", failure);
                if (operationId != null) {
                    claimJournal.rollback(operationId);
                }
                if (connection != null) {
                    try {
                        connection.rollback();
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1433", t);
                        // 连接可能已断开
                    }
                }
                discard(connection);
                connection = null;
                return false;
            } finally {
                closeQuietly(delete);
                closeQuietly(statement);
                if (connection != null) {
                    try {
                        connection.setAutoCommit(oldAutoCommit);
                    } catch (Throwable t) {
                        com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1446", t);
                        // 归还前恢复失败由池校验兜底
                    }
                }
                closeQuietly(connection);
            }
        }
    }

    @Override
    public void close() {
        Scheduler.TaskHandle timer = flushTimer;
        flushTimer = null;
        if (timer != null) {
            try {
                timer.cancel();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/storage/SqlStorage.java:1462", t);
                // 定时器可能已自然结束
            }
        }
        // P0-01：关服清理（刷盘、H2 SHUTDOWN、连接 close）也只允许在专用 JDBC 执行器执行。
        if (isJdbcExecutorThread()) {
            closeOnJdbc();
        } else {
            try {
                JDBC_EXECUTOR.submit(new Runnable() {
                    @Override public void run() { closeOnJdbc(); }
                }).get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (Throwable failure) {
                warnStorage("关闭数据库存储失败", failure);
            }
        }
    }

    private synchronized void closeOnJdbc() {
        if (closed) {
            return;
        }
        // 关服前必须同步把合并队列里的最后一批写入落库，不能丢冷却。
        flushPendingWritesOnJdbc();
        // H2 默认 DB_CLOSE_DELAY=-1 会把数据库引擎留在 JVM 里；插件 /reload 或
        // disable→enable 时新驱动 ClassLoader 会拿不到同一文件的锁。关服前显式
        // SHUTDOWN，确保文件锁和后台线程都被释放。
        shutdownH2();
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
        claimJournal.close();
    }

    @Override
    public boolean isCooldownAsync() {
        return true;
    }

    private long getLastLootOnJdbc(UUID uuid, String pointKey) {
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

    private boolean setLastLootOnJdbc(UUID uuid, String pointKey, long time) {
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
        removeChecked(uuid, pointKey);
    }

    private DeleteResult removeCheckedOnJdbc(UUID uuid, String pointKey) {
        if (uuid == null || pointKey == null || !available) {
            return DeleteResult.failed(0);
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
                return DeleteResult.ok(statement.executeUpdate());
            } catch (Throwable exception) {
                warnStorage("删除冷却记录失败", exception);
                discard(connection);
                connection = null;
                return DeleteResult.failed(0);
            } finally {
                closeQuietly(statement);
                closeQuietly(connection);
            }
        }
    }

    @Override
    public int remove(UUID uuid, Collection<String> pointKeys) {
        DeleteResult result = removeCheckedOnJdbc(uuid, pointKeys);
        return result.affected;
    }

    private DeleteResult removeCheckedOnJdbc(UUID uuid, Collection<String> pointKeys) {
        if (uuid == null || !available || pointKeys == null || pointKeys.isEmpty()) {
            return DeleteResult.failed(0);
        }
        synchronized (flushMonitor) {
            prunePending(uuid, pointKeys, false);
            return deleteInChunks(uuid, pointKeys, false);
        }
    }

    @Override
    public int removePoints(Collection<String> pointKeys) {
        return removePointsCheckedOnJdbc(pointKeys).affected;
    }

    private DeleteResult removePointsCheckedOnJdbc(Collection<String> pointKeys) {
        if (!available || pointKeys == null || pointKeys.isEmpty()) {
            return DeleteResult.failed(0);
        }
        synchronized (flushMonitor) {
            prunePending(null, pointKeys, true);
            return deleteInChunks(null, pointKeys, true);
        }
    }

    /** 删除/重置前丢弃仍在队列中的旧写入，防止后台批量刷盘把已清除的冷却又写回来。 */
    private void prunePending(UUID uuid, Collection<String> pointKeys, boolean allPlayers) {
        if (pendingCount.get() <= 0 && pendingLatest.isEmpty()) {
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
                    pendingCount.decrementAndGet();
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
        synchronized (outboxLock) {
            rewriteOutboxLocked();
        }
    }

    /**
     * 分块 DELETE ... IN (...)，避免 1 万个点位产生 1 万次 JDBC 往返。
     * 每批 400 个键，远低于 MySQL/H2 的参数上限；重复键先去重，计数才准确。
     */
    private DeleteResult deleteInChunks(UUID uuid, Collection<String> pointKeys, boolean allPlayers) {
        if (!available || pointKeys == null || pointKeys.isEmpty()) {
            return DeleteResult.failed(0);
        }
        Set<String> keys = new HashSet<String>();
        for (String key : pointKeys) {
            if (key != null && keys.size() < 100000) {
                keys.add(key);
            }
        }
        if (keys.isEmpty()) {
            return DeleteResult.ok(0);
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
            return DeleteResult.ok(count);
        } catch (Throwable exception) {
            warnStorage("批量删除冷却记录失败", exception);
            discard(connection);
            connection = null;
            // 失败必须显式返回 failed，部分计数不能伪装成全量成功。
            return DeleteResult.failed(count);
        } finally {
            closeQuietly(connection);
        }
    }

    @Override
    public int clearAll() {
        return clearAllCheckedOnJdbc().affected;
    }

    private DeleteResult clearAllCheckedOnJdbc() {
        if (!available) {
            return DeleteResult.failed(0);
        }
        synchronized (flushMonitor) {
            while (true) {
                PendingWrite write = pendingWrites.poll();
                if (write == null) {
                    break;
                }
                pendingCount.decrementAndGet();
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
                return DeleteResult.ok(statement.executeUpdate("DELETE FROM " + table));
            } catch (Throwable exception) {
                warnStorage("清空冷却表失败", exception);
                discard(connection);
                connection = null;
                return DeleteResult.failed(0);
            } finally {
                closeQuietly(statement);
                closeQuietly(connection);
            }
        }
    }

    @Override
    public int clean(long before, Collection<String> preserveKeys) {
        return cleanCheckedOnJdbc(before, preserveKeys).affected;
    }

    private DeleteResult cleanCheckedOnJdbc(long before, Collection<String> preserveKeys) {
        if (!available) {
            return DeleteResult.failed(0);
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
                return DeleteResult.ok(0);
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
            return DeleteResult.ok(count);
        } catch (Throwable exception) {
            warnStorage("清理过期冷却记录失败", exception);
            discard(connection);
            connection = null;
            return DeleteResult.failed(count);
        } finally {
            closeQuietly(resultSet);
            closeQuietly(keysStatement);
            closeQuietly(connection);
        }
        }
    }

    public boolean tryReserveSync(final UUID owner, final String pointKey, final String serverId,
                                  final String operationId, final long now, final long ttlMillis) {
        return callJdbcBlocking(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() {
                return Boolean.valueOf(tryReserveSyncOnJdbc(owner, pointKey, serverId, operationId, now, ttlMillis));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public boolean releaseReservationSync(final UUID owner, final String pointKey, final String operationId) {
        return callJdbcBlocking(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() {
                return Boolean.valueOf(releaseReservationSyncOnJdbc(owner, pointKey, operationId));
            }
        }, Boolean.FALSE).booleanValue();
    }

    public int cleanupExpiredReservationsSync(final long now, final long graceMillis) {
        Integer value = callJdbcBlocking(new java.util.concurrent.Callable<Integer>() {
            @Override public Integer call() {
                return Integer.valueOf(cleanupExpiredReservationsSyncOnJdbc(now, graceMillis));
            }
        }, Integer.valueOf(0));
        return value == null ? 0 : value.intValue();
    }

    public int importFromYaml(final File legacy) {
        Integer value = callJdbcBlocking(new java.util.concurrent.Callable<Integer>() {
            @Override public Integer call() {
                return Integer.valueOf(importFromYamlOnJdbc(legacy));
            }
        }, Integer.valueOf(-1));
        return value == null ? -1 : value.intValue();
    }

    @Override
    public long getLastLoot(final UUID uuid, final String pointKey) {
        Long value = callJdbcBlocking(new java.util.concurrent.Callable<Long>() {
            @Override public Long call() {
                return Long.valueOf(getLastLootOnJdbc(uuid, pointKey));
            }
        }, Long.valueOf(Storage.ERROR));
        return value == null ? Storage.ERROR : value.longValue();
    }

    @Override
    public boolean setLastLoot(final UUID uuid, final String pointKey, final long time) {
        return callJdbcBlocking(new java.util.concurrent.Callable<Boolean>() {
            @Override public Boolean call() {
                return Boolean.valueOf(setLastLootOnJdbc(uuid, pointKey, time));
            }
        }, Boolean.FALSE).booleanValue();
    }

    @Override
    public DeleteResult removeChecked(final UUID uuid, final String pointKey) {
        DeleteResult result = callJdbcBlocking(new java.util.concurrent.Callable<DeleteResult>() {
            @Override public DeleteResult call() {
                return removeCheckedOnJdbc(uuid, pointKey);
            }
        }, DeleteResult.failed(0));
        return result == null ? DeleteResult.failed(0) : result;
    }

    @Override
    public DeleteResult removeChecked(final UUID uuid, final Collection<String> pointKeys) {
        DeleteResult result = callJdbcBlocking(new java.util.concurrent.Callable<DeleteResult>() {
            @Override public DeleteResult call() {
                return removeCheckedOnJdbc(uuid, pointKeys);
            }
        }, DeleteResult.failed(0));
        return result == null ? DeleteResult.failed(0) : result;
    }

    @Override
    public DeleteResult removePointsChecked(final Collection<String> pointKeys) {
        DeleteResult result = callJdbcBlocking(new java.util.concurrent.Callable<DeleteResult>() {
            @Override public DeleteResult call() {
                return removePointsCheckedOnJdbc(pointKeys);
            }
        }, DeleteResult.failed(0));
        return result == null ? DeleteResult.failed(0) : result;
    }

    @Override
    public DeleteResult clearAllChecked() {
        DeleteResult result = callJdbcBlocking(new java.util.concurrent.Callable<DeleteResult>() {
            @Override public DeleteResult call() {
                return clearAllCheckedOnJdbc();
            }
        }, DeleteResult.failed(0));
        return result == null ? DeleteResult.failed(0) : result;
    }

    @Override
    public DeleteResult cleanChecked(final long before, final Collection<String> preserveKeys) {
        DeleteResult result = callJdbcBlocking(new java.util.concurrent.Callable<DeleteResult>() {
            @Override public DeleteResult call() {
                return cleanCheckedOnJdbc(before, preserveKeys);
            }
        }, DeleteResult.failed(0));
        return result == null ? DeleteResult.failed(0) : result;
    }

    public void flushPendingWrites() {
        callJdbcBlocking(new java.util.concurrent.Callable<Void>() {
            @Override public Void call() {
                flushPendingWritesOnJdbc();
                return null;
            }
        }, null);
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
