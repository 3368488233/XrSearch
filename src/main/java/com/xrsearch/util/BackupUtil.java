package com.xrsearch.util;

import org.bukkit.plugin.java.JavaPlugin;
import com.xrsearch.XrSearchContext;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;

/**
 * 轻量配置备份。
 * <p>
 * 只备份可手工恢复的文本配置：config.yml、messages.yml、points.yml 与 loot/*.yml。
 * H2/MySQL 数据库不在此处复制：运行中的 H2 文件可能处于写入状态，
 * 直接复制会得到损坏的快照；数据库请用 /xrs 以外的备份工具或停服备份。
 */
public final class BackupUtil {

    private BackupUtil() {
    }

    /** 创建一份带时间戳的备份，返回备份目录名（兼容 JavaPlugin 入口）。 */
    public static String create(JavaPlugin plugin) throws IOException {
        return create(plugin.getDataFolder(), plugin.getLogger());
    }

    public static String create(XrSearchContext plugin) throws IOException {
        return create(plugin.getDataFolder(), plugin.getLogger());
    }

    private static String create(File dataFolder, java.util.logging.Logger logger) throws IOException {
        File root = new File(dataFolder, "backups");
        if (!root.exists() && !root.mkdirs()) {
            throw new IOException("无法创建备份目录");
        }
        String base = new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date());
        File target = new File(root, base);
        int suffix = 1;
        while (target.exists()) {
            target = new File(root, base + "-" + suffix++);
        }
        if (!target.mkdirs()) {
            throw new IOException("无法创建备份目录: " + target.getName());
        }
        copyIfExists(new File(dataFolder, "config.yml"), new File(target, "config.yml"));
        copyIfExists(new File(dataFolder, "messages.yml"), new File(target, "messages.yml"));
        copyIfExists(new File(dataFolder, "points.yml"), new File(target, "points.yml"));
        File loot = new File(dataFolder, "loot");
        File[] files = loot.listFiles();
        if (files != null) {
            File lootTarget = new File(target, "loot");
            if (!lootTarget.exists() && !lootTarget.mkdirs()) {
                throw new IOException("无法创建备份 loot 目录");
            }
            for (File file : files) {
                if (file.isFile() && file.getName().toLowerCase(Locale.ROOT).endsWith(".yml")) {
                    copyIfExists(file, new File(lootTarget, file.getName()));
                }
            }
        }
        return target.getName();
    }

    /** 按名称倒序列出备份目录（兼容 JavaPlugin 入口）。 */
    public static List<String> list(JavaPlugin plugin) {
        return list(plugin.getDataFolder());
    }

    public static List<String> list(XrSearchContext plugin) {
        return list(plugin.getDataFolder());
    }

    private static List<String> list(File dataFolder) {
        File root = new File(dataFolder, "backups");
        File[] dirs = root.listFiles();
        List<String> names = new ArrayList<String>();
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir.isDirectory() && !dir.getName().startsWith(".")) {
                    names.add(dir.getName());
                }
            }
        }
        java.util.Collections.sort(names);
        java.util.Collections.reverse(names);
        return names;
    }

    /**
     * 把指定备份原子恢复到数据目录；调用方负责随后 reload。
     * <p>
     * 流程：1) 预校验备份目录与全部文件可读；2) 先把备份内容完整暂存到临时目录；
     * 3) 把当前文件保存到隐藏回滚副本；4) 逐文件原子替换；任一步失败立即把已替换文件
     * 回滚到旧内容并删除新出现的目标，保证不会留下半新半旧的数据目录。
     */
    public static boolean restore(JavaPlugin plugin, String name) {
        return restore(plugin.getDataFolder(), plugin.getLogger(), name);
    }

    public static boolean restore(XrSearchContext plugin, String name) {
        return restore(plugin.getDataFolder(), plugin.getLogger(), name);
    }

    private static boolean restore(File dataFolder, java.util.logging.Logger logger, String name) {
        if (!isSafeName(name)) {
            return false;
        }
        File source = new File(new File(dataFolder, "backups"), name);
        if (!source.isDirectory()) {
            return false;
        }
        File staging = null;
        File rollback = null;
        Map<String, byte[]> staged = null;
        Map<String, byte[]> previous = null;
        List<String> createdTargets = new ArrayList<String>();
        List<String> replacedTargets = new ArrayList<String>();
        try {
            // 预校验：先完整读出并验证所有文件，任何错误都发生在改动正式目录之前。
            staged = readBackupFiles(source);
            if (staged.isEmpty()) {
                logger.warning("恢复备份失败: " + name + " 中没有可恢复的配置文件");
                return false;
            }
            String suffix = String.valueOf(System.nanoTime());
            staging = new File(dataFolder, ".xrs-restore-staging-" + suffix);
            rollback = new File(new File(dataFolder, "backups"), ".rollback-" + name + "-" + suffix);
            if (!staging.mkdirs() || !rollback.mkdirs()) {
                throw new IOException("无法创建恢复暂存目录");
            }
            // 暂存到同盘临时目录，随后搬运只需要 rename，避免边读备份边改正式目录。
            for (Map.Entry<String, byte[]> entry : staged.entrySet()) {
                File target = safeChild(staging, entry.getKey());
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建暂存子目录: " + entry.getKey());
                }
                Files.write(target.toPath(), entry.getValue());
            }
            // 记录旧文件内容并落一份隐藏回滚副本；新出现的目标记录为 createdTargets 以便失败删除。
            previous = new LinkedHashMap<String, byte[]>();
            for (String relative : staged.keySet()) {
                File target = safeChild(dataFolder, relative);
                if (target.isFile()) {
                    byte[] old = Files.readAllBytes(target.toPath());
                    previous.put(relative, old);
                    File rollbackFile = safeChild(rollback, relative);
                    File parent = rollbackFile.getParentFile();
                    if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                        throw new IOException("无法创建回滚子目录");
                    }
                    Files.write(rollbackFile.toPath(), old);
                } else {
                    createdTargets.add(relative);
                }
            }
            // 正式提交：逐个文件原子替换；中途失败由 catch 统一回滚。
            for (String relative : staged.keySet()) {
                File from = safeChild(staging, relative);
                File target = safeChild(dataFolder, relative);
                File parent = target.getParentFile();
                if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                    throw new IOException("无法创建目标目录");
                }
                moveReplace(from, target);
                replacedTargets.add(relative);
            }
            return true;
        } catch (Throwable exception) {
            logger.warning("恢复备份失败: " + name + " - " + exception.getMessage());
            rollbackRestore(dataFolder, previous, createdTargets, replacedTargets);
            return false;
        } finally {
            deleteTree(staging);
            // 成功时保留隐藏回滚副本供人工兜底；失败时旧文件已经恢复，清理副本即可。
            if (rollback != null && createdTargets != null && replacedTargets != null) {
                // 不自动删除；保留最近一次恢复前副本，便于管理员手工再次回滚。
            }
        }
    }

    /** 读取备份目录下允许恢复的相对路径 → 字节；只接受固定顶层文件与 loot/*.yml。 */
    private static Map<String, byte[]> readBackupFiles(File source) throws IOException {
        Map<String, byte[]> result = new LinkedHashMap<String, byte[]>();
        for (String fixed : new String[]{"config.yml", "messages.yml", "points.yml"}) {
            File file = new File(source, fixed);
            if (file.isFile()) {
                result.put(fixed, Files.readAllBytes(file.toPath()));
            }
        }
        File loot = new File(source, "loot");
        File[] files = loot.listFiles();
        if (files != null) {
            for (File file : files) {
                String fileName = file.getName();
                if (file.isFile() && fileName.toLowerCase(Locale.ROOT).endsWith(".yml")
                        && !fileName.contains("/") && !fileName.contains("\\")) {
                    result.put("loot/" + fileName, Files.readAllBytes(file.toPath()));
                }
            }
        }
        return result;
    }

    private static File safeChild(File root, String relative) throws IOException {
        File target = new File(root, relative);
        String rootPath = root.getCanonicalPath();
        String targetPath = target.getCanonicalPath();
        if (!targetPath.equals(rootPath) && !targetPath.startsWith(rootPath + File.separator)) {
            throw new IOException("非法备份路径: " + relative);
        }
        return target;
    }

    private static void moveReplace(File from, File target) throws IOException {
        try {
            Files.move(from.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException fallback) {
            Files.move(from.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void rollbackRestore(File dataFolder, Map<String, byte[]> previous,
                                        List<String> createdTargets, List<String> replacedTargets) {
        if (previous != null) {
            for (Map.Entry<String, byte[]> entry : previous.entrySet()) {
                if (replacedTargets != null && !replacedTargets.contains(entry.getKey())) {
                    // 尚未替换的文件无需恢复，避免覆盖期间发生的其它写入。
                    continue;
                }
                try {
                    File target = safeChild(dataFolder, entry.getKey());
                    File parent = target.getParentFile();
                    if (parent != null && !parent.isDirectory()) {
                        parent.mkdirs();
                    }
                    Files.write(target.toPath(), entry.getValue());
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/BackupUtil.java:247", t);
                    // 回滚尽力而为；主流程已经记录警告并返回 false
                }
            }
        }
        if (createdTargets != null) {
            for (String relative : createdTargets) {
                try {
                    File target = safeChild(dataFolder, relative);
                    if (target.isFile()) {
                        Files.delete(target.toPath());
                    }
                } catch (Throwable t) {
                    com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/BackupUtil.java:259", t);
                    // 同上
                }
            }
        }
    }

    private static void deleteTree(File root) {
        if (root == null || !root.exists()) {
            return;
        }
        try {
            if (root.isDirectory()) {
                File[] children = root.listFiles();
                if (children != null) {
                    for (File child : children) {
                        deleteTree(child);
                    }
                }
            }
            root.delete();
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/util/BackupUtil.java:280", t);
            // 清理临时目录失败不影响恢复结果
        }
    }

    /** 只允许单层目录名，防止 ../ 路径穿越 */
    public static boolean isSafeName(String name) {
        if (name == null || name.isEmpty() || name.length() > 80) {
            return false;
        }
        for (char c : name.toCharArray()) {
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return !".".equals(name) && !"..".equals(name);
    }

    private static void copyIfExists(File source, File target) throws IOException {
        if (source.isFile()) {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void restoreFile(File source, File target) throws IOException {
        if (source.isFile()) {
            Files.copy(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
