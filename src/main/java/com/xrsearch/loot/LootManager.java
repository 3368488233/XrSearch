package com.xrsearch.loot;

import com.xrsearch.util.FileUtil;
import com.xrsearch.compat.Scheduler;
import com.xrsearch.compat.ServerThreads;
import com.xrsearch.XrSearchContext;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;
import java.util.concurrent.atomic.AtomicLong;
import java.nio.file.Files;

/**
 * 战利品表管理器。
 * <p>
 * 负责从 plugins/XrSearch/loot/ 目录加载所有 .yml 文件，
 * 并提供创建、删除、查询、保存等操作。
 */
public class LootManager {

    private final File dataFolder;
    private final Logger logger;
    private final String version;
    private final ResourceSaver resourceSaver;
    private final File folder;
    /**
     * 读多写少：用 volatile 快照 + ConcurrentHashMap。
     * loadAll 在本地构建完整新表后一次性替换，Folia 搜索线程不会读到 clear 到一半的空表。
     */
    private volatile Map<String, LootTable> tables = new ConcurrentHashMap<String, LootTable>();
    private final LootRoller roller = new LootRoller();
    /**
     * 表内容版本号，供网页编辑器缓存 JSON 列表；任何增删改都会递增。
     * <p>
     * 用 AtomicLong 而不是 volatile long + revision++：写入方虽然都持有管理器锁，
     * 但读方（网页线程）不持锁，原子自增可以把“读-改-写”三步合成一步，
     * 以后即使新增了不加锁的写入路径也不会丢版本号。
     */
    private final AtomicLong revision =
            new AtomicLong(0L);
    /**
     * 旧默认表清理只需要在每个插件实例生命周期内做一次。
     * /xrs reload 和网页保存都会反复调用 loadAll；没有新文件被释放时重复扫描
     * 整个 loot 目录并计算旧表 SHA 是纯浪费，尤其是有大量自建表的服务器。
     */
    private boolean legacyDefaultsCleaned = false;

    /** 释放内置示例表的最小抽象，测试环境不需要运行中的 JavaPlugin。 */
    interface ResourceSaver {
        void save(String resource);
    }

    public LootManager(XrSearchContext plugin) {
        this(plugin.getDataFolder(), plugin.getLogger(), plugin.getDescription().getVersion(),
                new ResourceSaver() {
                    @Override
                    public void save(String resource) {
                        plugin.saveResource(resource, false);
                    }
                });
    }

    /** 测试/内嵌构造：只依赖数据目录、日志与版本号。 */
    LootManager(File dataFolder, Logger logger, String version) {
        this(dataFolder, logger, version, new ResourceSaver() {
            @Override
            public void save(String resource) {
                // 测试环境没有插件资源；示例表由测试自己准备
            }
        });
    }

    LootManager(File dataFolder, Logger logger, String version, ResourceSaver saver) {
        this.dataFolder = dataFolder;
        this.logger = logger;
        this.version = version;
        this.resourceSaver = saver;
        this.folder = new File(dataFolder, "loot");
    }

    /** 异步重载阶段构建的完整战利品表快照，主线程仅做引用替换（P0-02）。 */
    public static final class StagedLoad {
        private final Map<String, LootTable> loaded;
        private final int ymlCount;
        private final boolean keepOld;

        private StagedLoad(Map<String, LootTable> loaded, int ymlCount, boolean keepOld) {
            this.loaded = loaded;
            this.ymlCount = ymlCount;
            this.keepOld = keepOld;
        }
    }

    /** 加载全部战利品表，首次启动时释放自带示例 */
    public synchronized void loadAll() {
        applyStagedLoad(stageLoad());
    }

    /**
     * P0-02：只在工作线程读取/解析 loot 目录并构建完整新表，不修改运行中的 tables 引用。
     * 调用方随后必须在主线程调用 {@link #applyStagedLoad(StagedLoad)} 一次性替换快照。
     */
    public synchronized StagedLoad stageLoad() {
        Map<String, LootTable> loaded = new LinkedHashMap<String, LootTable>();
        if (!folder.exists() && !folder.mkdirs()) {
            // 磁盘暂时不可写时保留旧表，不能让正在运行的服瞬间变成空表。
            logger.warning("无法创建 loot 目录：" + folder.getAbsolutePath());
            return new StagedLoad(null, 0, true);
        }
        // 旧默认表清理是升级动作，不需要每次 /xrs reload 都扫描整个目录。
        if (!legacyDefaultsCleaned) {
            cleanupRemovedDefaults();
            legacyDefaultsCleaned = true;
        }
        // 仅首次安装补齐示例表；后续版本升级只刷新标记，不复活管理员主动删除的表。
        ensureDefaultsOnce();
        File[] files = folder.listFiles();
        if (files == null) {
            logger.warning("无法读取 loot 目录，保留当前战利品表。");
            return new StagedLoad(null, 0, true);
        }
        int ymlCount = 0;
        for (File file : files) {
            if (!file.isFile() || !file.getName().toLowerCase(Locale.ROOT).endsWith(".yml")) {
                continue;
            }
            ymlCount++;
            String rawName = file.getName().substring(0, file.getName().length() - 4);
            if (rawName.length() > 64 || !rawName.equals(LootTable.safeName(rawName))) {
                logger.warning("跳过文件名不合规的战利品表（请改用小写字母/数字/下划线/短横线）: "
                        + file.getName());
                continue;
            }
            if (file.length() == 0L) {
                // 0 字节通常是磁盘写入被截断，不能把运行中的表替换成空表。
                LootTable previous = getTable(rawName);
                if (previous != null) {
                    loaded.put(previous.getName().toLowerCase(Locale.ROOT), previous);
                    logger.warning("战利品表文件为空，保留内存旧表: " + file.getName());
                    continue;
                }
            }
            try {
                LootTable table = LootTable.load(file);
                loaded.put(table.getName().toLowerCase(Locale.ROOT), table);
            } catch (Throwable exception) {
                // 单张表语法写坏时保留内存里的旧对象，避免一次手误让整张表在运行中消失；
                // 重启后仍会以磁盘文件为准并明确报错，管理员可以修复 YAML。
                String baseName = file.getName().substring(0, file.getName().length() - 4);
                LootTable previous = getTable(baseName);
                if (previous != null) {
                    loaded.put(previous.getName().toLowerCase(Locale.ROOT), previous);
                }
                logger.warning("加载战利品表失败: " + file.getName() + " - " + exception.getMessage());
            }
        }
        if (loaded.isEmpty() && !tables.isEmpty() && ymlCount > 0) {
            // 目录里确实有 yml，但全部读取失败（权限/磁盘错误/YAML 损坏）时保留旧表。
            // 如果目录里一个 yml 都没有，说明管理员主动删光了表，应接受空表而不是复活旧数据。
            logger.warning("本次没有成功加载任何战利品表，保留当前内存表。");
            return new StagedLoad(null, ymlCount, true);
        }
        return new StagedLoad(loaded, ymlCount, false);
    }

    /** 主线程一次性替换战利品表快照；旧会话仍持有其创建时捕获的 LootTable 对象。 */
    public synchronized void applyStagedLoad(StagedLoad staged) {
        if (staged == null || staged.keepOld || staged.loaded == null) {
            return;
        }
        // 先替换表快照，再递增 revision。网页缓存读取的是“revision + tables”两个
        // volatile 字段；反过来写会让网页把旧表列表缓存到新 revision 下，短暂显示旧数据。
        tables = new ConcurrentHashMap<String, LootTable>(staged.loaded);
        revision.incrementAndGet();
        logger.info("已加载 " + staged.loaded.size() + " 张战利品表。");
    }

    /** 1.4.0 及更早版本自动释放过的怪物默认表，仅用于升级清理。 */
    private static final String[] LEGACY_MOB_DEFAULTS = {
            "mob_zombie.yml",
            "mob_zombie_gear.yml",
            "mob_zombie_nether.yml",
            "mob_baby_zombie.yml",
            "mob_creeper.yml",
            "mob_elite_zombie.yml",
            "mob_skeleton.yml",
            "mob_skeleton_gear.yml",
            "mob_skeleton_king.yml",
            "mob_spider.yml",
            "mob_villager_librarian.yml"
    };

    /**
     * 1.3.15 及更早版本释放过的旧默认表内容指纹。
     * 只有文件名和内容都与旧默认表一致时才删除；管理员改过任何一个字节都保留，
     * 避免“同名自建表”在升级时被误删。
     */
    private static final Map<String, String> LEGACY_DEFAULT_SHA256 = new HashMap<String, String>();
    static {
        LEGACY_DEFAULT_SHA256.put("npc_supply.yml", "b96457f04392f15c292ed9dc67766521e0b5c1f0a59843d63cb6cc30bd0b2522");
        LEGACY_DEFAULT_SHA256.put("fishing_default.yml", "b1ffcb5674aae0edae3e68a174c9f1b2b2fde1eea4de43c864284614105a1212");
        LEGACY_DEFAULT_SHA256.put("mining_loot.yml", "4bd189a8b97f5fa98257ec6452fb16c581eda2dc8085cb7c7432517b7653eab6");
        LEGACY_DEFAULT_SHA256.put("mining_rare.yml", "2cac3447e118f452405c5e0d33e3d4c4ac5a2482e96e16dd69cc6f2c19f2a847");
        LEGACY_DEFAULT_SHA256.put("vote_reward.yml", "6c23b08d6b8404961e723d3b865af424bc4e050d720854f9eff8fb0d5acb4aa3");
        LEGACY_DEFAULT_SHA256.put("mob_zombie.yml", "5539933b9585bfd2cc37d85846d1ec24f9c63bdad800e5d537f20b4867618db2");
        LEGACY_DEFAULT_SHA256.put("mob_zombie_gear.yml", "fb57440ac5a3e3cd97417c42fa25904928c09b0cbff0afefe6d19d1c7dfa6c14");
        LEGACY_DEFAULT_SHA256.put("mob_zombie_nether.yml", "cf91d1b7f22d6b92f3a96583f229ec620b28a2e6bbe714c67140e9e0b6ca0b60");
        LEGACY_DEFAULT_SHA256.put("mob_baby_zombie.yml", "724eb982f8667007aea1dbdaff03df4f6b3a6be874e102642856804c8859e60b");
        LEGACY_DEFAULT_SHA256.put("mob_creeper.yml", "1d0ee3011d13df0aad74bb196782406745c3cdb68c7f2593a5a5dbfa31b420f7");
        LEGACY_DEFAULT_SHA256.put("mob_elite_zombie.yml", "3210e1e7df3040b15b3dd5e0cee6345d5fd3747696bfa9bf29ed5790f9f9c156");
        LEGACY_DEFAULT_SHA256.put("mob_skeleton.yml", "68befbf87af4e046569dfe45dd4a3226302eece880870f578aa6e4b04f95af65");
        LEGACY_DEFAULT_SHA256.put("mob_skeleton_gear.yml", "75274862946162a87353917155d6a28e74840e43a8185d090aa107dde9df57bd");
        LEGACY_DEFAULT_SHA256.put("mob_skeleton_king.yml", "cbbd5c0afe1adf92d0cba2e6ba800dbc150dc84284955694afdd06beb5c36bef");
        LEGACY_DEFAULT_SHA256.put("mob_spider.yml", "a00128d9ad8fbdac836cf6ecfc6c99f27a09b52df8491619278743a70c7baaec");
        LEGACY_DEFAULT_SHA256.put("mob_villager_librarian.yml", "4682b15b3877be9d42ea530b330a1054d85e646b1ea31477e9fed8a3f107dd42");
    }

    /** 升级到新版本时补齐新增的示例表；用户主动删除后不会在每次重载时反复生成 */
    private void ensureDefaultsOnce() {
        File marker = new File(dataFolder, ".defaults-version");
        String current = version;
        if (marker.isFile()) {
            try {
                String installed = new String(
                        Files.readAllBytes(marker.toPath()),
                        StandardCharsets.UTF_8).trim();
                if (current.equals(installed)) {
                    return;
                }
                // 1.4.1 没有新增示例表。升级时只刷新标记，不能把管理员主动删除的
                // civilian/military/classified 又释放回来；后续版本若新增默认表，
                // 应在这里按版本号单独列出，而不是无条件全量补齐。
                if (!installed.isEmpty()) {
                    writeDefaultsMarker();
                    return;
                }
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootManager.java:250", t);
                // 标记损坏时按首次安装处理，补齐缺失的示例表。
            }
        }
        extractDefaults();
        writeDefaultsMarker();
    }

    private void writeDefaultsMarker() {
        File marker = new File(dataFolder, ".defaults-version");
        try {
            FileUtil.saveText(version, marker);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootManager.java:262", t);
            // 标记失败不影响表加载，下次会再补齐缺失文件
        }
    }

    /** 释放 jar 内自带的示例表 */
    private void extractDefaults() {
        String[] defaults = {
                "loot/civilian.yml",
                "loot/military.yml",
                "loot/classified.yml"
        };
        for (String resource : defaults) {
            try {
                File target = new File(dataFolder, resource);
                if (!target.exists()) {
                    resourceSaver.save(resource);
                }
            } catch (Throwable exception) {
                logger.warning("释放默认战利品表失败: " + resource + " - " + exception.getMessage());
            }
        }
    }


    /**
     * 1.4.0 移除了怪物、NPC、钓鱼、方块掉落、投票与发射器玩法。
     * 升级服务器时只删除旧版本自动释放过的默认表，避免误删管理员自建的
     * 同名风格表（例如 mob_arena.yml）。自定义表一律保留。
     */
    private void cleanupRemovedDefaults() {
        File[] files = folder.listFiles();
        if (files == null) {
            return;
        }
        java.util.Set<String> removed = new java.util.HashSet<String>();
        removed.add("npc_supply.yml");
        removed.add("fishing_default.yml");
        removed.add("mining_loot.yml");
        removed.add("mining_rare.yml");
        removed.add("vote_reward.yml");
        for (String legacyMob : LEGACY_MOB_DEFAULTS) {
            removed.add(legacyMob);
        }
        for (File file : files) {
            if (file == null || !file.isFile()) {
                continue;
            }
            String name = file.getName().toLowerCase(Locale.ROOT);
            if (!name.endsWith(".yml") || !removed.contains(name)) {
                continue;
            }
            String expected = LEGACY_DEFAULT_SHA256.get(name);
            if (expected == null || !expected.equalsIgnoreCase(sha256(file))) {
                logger.info("保留与旧默认表同名的自定义文件: " + file.getName());
                continue;
            }
            try {
                if (file.delete()) {
                    logger.info("已删除旧版本遗留的默认表: " + file.getName());
                } else {
                    logger.warning("无法删除旧版本遗留的默认表: " + file.getName());
                }
            } catch (Throwable exception) {
                logger.warning("删除旧默认表失败: " + file.getName() + " - " + exception.getMessage());
            }
        }
    }

    /** 流式计算 SHA-256，避免为了识别旧默认表把大文件整个读进内存。 */
    private static String sha256(File file) {
        InputStream input = null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            input = Files.newInputStream(file.toPath());
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            byte[] hashed = digest.digest();
            StringBuilder text = new StringBuilder(hashed.length * 2);
            for (byte value : hashed) {
                text.append(Character.forDigit((value >>> 4) & 0xF, 16));
                text.append(Character.forDigit(value & 0xF, 16));
            }
            return text.toString();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootManager.java:351", t);
            return "";
        } finally {
            if (input != null) {
                try {
                    input.close();
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootManager.java:357", t);
                    // 忽略
                }
            }
        }
    }

    /** 取表（不区分大小写） */
    public LootTable getTable(String name) {
        if (name == null) {
            return null;
        }
        return tables.get(name.toLowerCase(Locale.ROOT));
    }

    /** 判断表是否存在 */
    public boolean exists(String name) {
        return getTable(name) != null;
    }

    /** 创建一张新表 */
    public synchronized LootTable create(String name) {
        String safe = LootTable.safeName(name);
        if (exists(safe) || fileOf(safe).exists()) {
            // 内存表不存在但磁盘有同名文件，通常是上次加载失败的坏表；不能直接覆盖。
            return null;
        }
        LootTable table = new LootTable(safe);
        table.setDisplayName("&f" + name);
        // 先登记再保存，save() 会校验对象身份，防止旧编辑器继续写回已删除/已重载的表。
        tables.put(table.getName().toLowerCase(Locale.ROOT), table);
        if (!save(table)) {
            // 文件写失败时不要把内存表留在列表里，否则重启后表会消失。
            tables.remove(table.getName().toLowerCase(Locale.ROOT), table);
            return null;
        }
        return table;
    }

    /**
     * 复制一张表到新名字。
     * 从磁盘重新读取，避免把编辑器中未保存的旧对象状态带进副本。
     */
    public synchronized boolean copy(String sourceName, String targetName) {
        LootTable source = getTable(sourceName);
        if (source == null) {
            return false;
        }
        String safe = LootTable.safeName(targetName);
        if (safe.equalsIgnoreCase(source.getName()) || exists(safe)) {
            return false;
        }
        File sourceFile = fileOf(source.getName());
        File targetFile = fileOf(safe);
        if (!sourceFile.isFile() || targetFile.exists()) {
            return false;
        }
        try {
            LootTable copy = LootTable.load(sourceFile);
            copy.setName(safe);
            copy.setDisplayName(source.getDisplayName() + " &7副本");
            tables.put(safe.toLowerCase(Locale.ROOT), copy);
            if (!save(copy)) {
                tables.remove(safe.toLowerCase(Locale.ROOT), copy);
                return false;
            }
            return true;
        } catch (Throwable exception) {
            tables.remove(safe.toLowerCase(Locale.ROOT));
            logger.warning("复制战利品表失败: " + sourceName + " -> " + targetName
                    + " - " + exception.getMessage());
            return false;
        }
    }

    /**
     * 重命名一张表，并把表文件同步改名。
     * 点位与其它表的子奖池引用由调用方通过 renameTable/renameCollectionReferences 处理。
     */
    public synchronized boolean rename(String oldName, String newName) {
        LootTable table = getTable(oldName);
        if (table == null) {
            return false;
        }
        String safe = LootTable.safeName(newName);
        if (safe.equalsIgnoreCase(table.getName()) || exists(safe)) {
            return false;
        }
        String oldTableName = table.getName();
        File oldFile = fileOf(oldTableName);
        File newFile = fileOf(safe);
        if (!oldFile.isFile() || newFile.exists()) {
            return false;
        }
        String oldKey = oldTableName.toLowerCase(Locale.ROOT);
        String newKey = safe.toLowerCase(Locale.ROOT);
        String oldDisplay = table.getDisplayName();
        boolean fileMoved = false;
        boolean memoryChanged = false;
        try {
            try {
                Files.move(oldFile.toPath(), newFile.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable atomicFailed) {
                Files.move(oldFile.toPath(), newFile.toPath());
            }
            fileMoved = true;
            tables.remove(oldKey);
            table.setName(safe);
            // 默认显示名就是 &f+表名；重命名时一起改，避免 /xrs info 标题仍显示旧名。
            if (("&f" + oldTableName).equals(table.getDisplayName())) {
                table.setDisplayName("&f" + safe);
            }
            tables.put(newKey, table);
            memoryChanged = true;
            // 文件名就是表名，内容里只有 display-name 可能还写着旧名字；
            // 写回一次让磁盘与内存一致；写失败必须回滚文件与内存，避免磁盘/内存表名分叉。
            if (!save(table)) {
                rollbackRename(table, oldKey, newKey, oldTableName, oldDisplay, fileMoved ? newFile : null, oldFile);
                return false;
            }
            return true;
        } catch (Throwable exception) {
            // 移动到一半/插入 HashMap 后才异常也要恢复，否则磁盘与内存会永久分叉。
            if (!fileMoved && newFile.isFile() && !oldFile.exists()) {
                fileMoved = true;
            }
            if (memoryChanged || tables.get(oldKey) != table || !oldTableName.equals(table.getName())) {
                rollbackRename(table, oldKey, newKey, oldTableName, oldDisplay,
                        fileMoved ? newFile : null, oldFile);
            } else if (fileMoved) {
                rollbackRenameFile(newFile, oldFile);
            }
            logger.warning("重命名战利品表失败: " + oldName + " -> " + newName
                    + " - " + exception.getMessage());
            return false;
        }
    }

    /** 重命名失败后的内存与文件回滚；调用方必须持有 LootManager 锁。 */
    private void rollbackRename(LootTable table, String oldKey, String newKey,
                                String oldTableName, String oldDisplay,
                                File newFile, File oldFile) {
        tables.remove(newKey, table);
        table.setName(oldTableName);
        table.setDisplayName(oldDisplay);
        tables.put(oldKey, table);
        if (newFile != null) {
            rollbackRenameFile(newFile, oldFile);
        }
    }

    private void rollbackRenameFile(File newFile, File oldFile) {
        try {
            if (newFile.isFile() && !oldFile.exists()) {
                Files.move(newFile.toPath(), oldFile.toPath());
            }
        } catch (Throwable rollbackFailed) {
            logger.warning("重命名回滚文件失败: " + newFile.getName() + " -> "
                    + oldFile.getName() + " - " + rollbackFailed.getMessage());
        }
    }

    /** 把所有表里对旧表名的子奖池引用改成新表名，返回修改的表数量 */
    public synchronized int renameCollectionReferences(String oldName, String newName) {
        int changed = 0;
        for (LootTable table : new ArrayList<LootTable>(tables.values())) {
            if (table.replaceCollection(oldName, newName)) {
                if (save(table)) {
                    changed++;
                } else {
                    logger.warning("子奖池引用改名后保存失败: " + table.getName()
                            + "，重启后该表可能仍引用旧表名");
                }
            }
        }
        return changed;
    }

    /** 删除一张表 */
    public synchronized boolean delete(String name) {
        LootTable table = getTable(name);
        if (table == null) {
            return false;
        }
        File file = fileOf(table.getName());
        if (file.exists() && !file.delete()) {
            // 删除失败时保留内存表，避免界面显示已删除但重启后又出现。
            logger.warning("无法删除文件：" + file.getAbsolutePath());
            return false;
        }
        String deletedName = table.getName();
        tables.remove(deletedName.toLowerCase(Locale.ROOT));
        // 删除表后清掉其它表对它的子奖池引用，避免 /compat 长期报告失效引用。
        for (LootTable other : new ArrayList<LootTable>(tables.values())) {
            if (other.removeCollection(deletedName)) {
                if (!save(other)) {
                    logger.warning("删除表后清理子奖池引用失败: " + other.getName()
                            + "，重启后可能重新出现旧引用");
                }
            }
        }
        revision.incrementAndGet();
        return true;
    }

    /**
     * 网页编辑器专用：把已经通过 LootTable.load 校验的 YAML 原文原子写盘。
     * 必须与 GUI 的 save() 共用同一把管理器锁，否则两个保存请求会交叉覆盖文件，
     * 造成磁盘内容和内存表不一致。
     */
    public synchronized boolean saveRaw(String name, String body) {
        LootTable table = getTable(name);
        if (table == null) {
            return false;
        }
        return saveRaw(table, body);
    }

    /**
     * 带对象身份校验的原文保存。
     * <p>
     * 网页请求在“校验 YAML”和“真正写盘”之间可能遇到 /xrs reload 或另一个保存请求；
     * 调用方捕获的 LootTable 已经失效时，不能只按同名表写入，否则会用旧请求覆盖新配置。
     */
    public synchronized boolean saveRaw(LootTable expected, String body) {
        return saveRaw(expected, expected == null ? null : expected.getName(), body);
    }

    /**
     * 带对象身份与表名双重校验的原文保存。
     * <p>
     * 网页请求校验 YAML 期间表可能被 /xrs rename 改名；只校验对象身份会让旧原文
     * 写进新表名的文件，覆盖管理员刚改好的配置。expectedName 必须与当前表名一致。
     */
    public synchronized boolean saveRaw(LootTable expected, String expectedName, String body) {
        if (expected == null || expectedName == null || body == null) {
            return false;
        }
        if (!expectedName.equals(expected.getName())) {
            logger.warning("拒绝保存已改名的战利品表原文: " + expectedName
                    + " -> " + expected.getName());
            return false;
        }
        String key = expected.getName().toLowerCase(Locale.ROOT);
        if (tables.get(key) != expected) {
            logger.warning("拒绝保存已失效的战利品表原文: " + expected.getName());
            return false;
        }
        try {
            FileUtil.saveText(body, fileOf(expected.getName()));
            revision.incrementAndGet();
            return true;
        } catch (Throwable exception) {
            logger.warning("保存战利品表原文失败: " + expected.getName()
                    + " - " + exception.getMessage());
            return false;
        }
    }

    /**
     * 异步原子保存（P0-02）：GUI 编辑线程只做对象身份/版本前置校验，序列化与
     * FileUtil.saveYaml 在异步线程执行；回调真正回到调用方线程前校验表对象仍有效。
     * 写盘失败或表已被重载/替换时回调 false，由调用方明确提示保存失败。
     */
    public void saveAsync(final LootTable table, final java.util.function.Consumer<Boolean> callback) {
        final boolean accepted;
        final String key;
        final String tableName;
        final org.bukkit.configuration.file.YamlConfiguration snapshot;
        synchronized (this) {
            key = table == null ? null : table.getName().toLowerCase(Locale.ROOT);
            accepted = table != null && tables.get(key) == table;
            if (!accepted) {
                logger.warning("拒绝异步保存已失效的战利品表对象: "
                        + (table == null ? "null" : table.getName()));
                snapshot = null;
                tableName = null;
            } else {
                // 深拷贝快照：后台线程不再读取可变表对象，避免与后续 GUI 编辑并发撕裂。
                tableName = table.getName();
                snapshot = table.snapshotConfig();
            }
        }
        if (!accepted) {
            if (callback != null) {
                callback.accept(Boolean.FALSE);
            }
            return;
        }
        try {
            Scheduler.runAsync(new Runnable() {
                @Override
                public void run() {
                    boolean ok = false;
                    try {
                        boolean current;
                        synchronized (LootManager.this) {
                            current = tables.get(key) == table;
                        }
                        if (!current) {
                            logger.warning("异步保存写盘前表对象已失效，拒绝覆盖新配置: " + tableName);
                        } else if (!folder.exists() && !folder.mkdirs()) {
                            logger.warning("无法创建 loot 目录");
                        } else {
                            // 锁外写盘：主线程 reload 应用快照不需要等待磁盘 IO。
                            com.xrsearch.util.FileUtil.saveYaml(snapshot, fileOf(tableName));
                            synchronized (LootManager.this) {
                                if (tables.get(key) == table) {
                                    revision.incrementAndGet();
                                    ok = true;
                                } else {
                                    logger.warning("异步保存完成时表对象已失效，请重新加载: " + tableName);
                                }
                            }
                        }
                    } catch (Throwable exception) {
                        logger.warning("保存战利品表失败: " + tableName + " - " + exception.getMessage());
                        ok = false;
                    }
                    if (callback != null) {
                        try {
                            callback.accept(Boolean.valueOf(ok));
                        } catch (Throwable t) {
                            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/LootManager.java:679", t);
                            // 回调异常不影响管理器状态
                        }
                    }
                }
            });
        } catch (Throwable failure) {
            logger.warning("无法调度战利品表异步保存: " + failure.getMessage());
            if (callback != null) {
                callback.accept(Boolean.FALSE);
            }
        }
    }

    /** 同步保存入口保留给启动/测试/非服务器线程；服务器主线程调用会被拒绝（P0-02）。 */
    public synchronized boolean save(LootTable table) {
        if (ServerThreads.isServerThread()) {
            logger.warning("拒绝在服务器主线程/区域线程执行战利品表文件写入: "
                    + (table == null ? "null" : table.getName()));
            return false;
        }
        if (table == null) {
            return false;
        }
        String key = table.getName().toLowerCase(Locale.ROOT);
        if (tables.get(key) != table) {
            // 编辑器打开期间 /xrs reload 或网页保存会替换表对象；
            // 旧对象继续写盘会把刚加载的新配置覆盖掉。
            logger.warning("拒绝保存已失效的战利品表对象: " + table.getName());
            return false;
        }
        File file = fileOf(table.getName());
        try {
            if (!folder.exists() && !folder.mkdirs()) {
                logger.warning("无法创建 loot 目录");
                return false;
            }
            // LootTable.save -> FileUtil.saveYaml 已经是“同目录临时文件 + 原子替换”，
            // 这里不要再套一层临时文件；写盘失败时旧表保持完整。
            table.save(file);
            revision.incrementAndGet();
            return true;
        } catch (Throwable exception) {
            logger.warning("保存战利品表失败: " + table.getName() + " - " + exception.getMessage());
            return false;
        }
    }

    /** 当前注册的是否仍是这个表对象（GUI 编辑器防旧引用） */
    public boolean isCurrent(LootTable table) {
        return table != null && tables.get(table.getName().toLowerCase(Locale.ROOT)) == table;
    }

    /** 表对应的文件 */
    public File fileOf(String name) {
        return new File(folder, LootTable.safeName(name) + ".yml");
    }

    /** 全部表；按表名排序，保证命令与网页列表顺序稳定 */
    public Collection<LootTable> getTables() {
        List<LootTable> list = new ArrayList<LootTable>(tables.values());
        java.util.Collections.sort(list, new java.util.Comparator<LootTable>() {
            @Override
            public int compare(LootTable left, LootTable right) {
                return left.getName().compareToIgnoreCase(right.getName());
            }
        });
        return list;
    }

    /** 表内容版本号；网页编辑器用它判断列表 JSON 缓存是否还有效 */
    public long getRevision() {
        return revision.get();
    }

    /** 全部表名；排序规则与 getTables 一致 */
    public List<String> getNames() {
        List<String> list = new ArrayList<String>(tables.keySet());
        java.util.Collections.sort(list, String.CASE_INSENSITIVE_ORDER);
        return list;
    }

    /** 抽取引擎 */
    public LootRoller getRoller() {
        return roller;
    }

}
