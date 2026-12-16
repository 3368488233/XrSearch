package com.xrsearch.util;

import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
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

    /** 创建一份带时间戳的备份，返回备份目录名 */
    public static String create(JavaPlugin plugin) throws IOException {
        File root = new File(plugin.getDataFolder(), "backups");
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
        copyIfExists(new File(plugin.getDataFolder(), "config.yml"), new File(target, "config.yml"));
        copyIfExists(new File(plugin.getDataFolder(), "messages.yml"), new File(target, "messages.yml"));
        copyIfExists(new File(plugin.getDataFolder(), "points.yml"), new File(target, "points.yml"));
        File loot = new File(plugin.getDataFolder(), "loot");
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

    /** 按名称倒序列出备份目录 */
    public static List<String> list(JavaPlugin plugin) {
        File root = new File(plugin.getDataFolder(), "backups");
        File[] dirs = root.listFiles();
        List<String> names = new ArrayList<String>();
        if (dirs != null) {
            for (File dir : dirs) {
                if (dir.isDirectory()) {
                    names.add(dir.getName());
                }
            }
        }
        java.util.Collections.sort(names);
        java.util.Collections.reverse(names);
        return names;
    }

    /** 把指定备份覆盖回数据目录；调用方负责随后 reload */
    public static boolean restore(JavaPlugin plugin, String name) {
        if (!isSafeName(name)) {
            return false;
        }
        File source = new File(new File(plugin.getDataFolder(), "backups"), name);
        if (!source.isDirectory()) {
            return false;
        }
        try {
            restoreFile(new File(source, "config.yml"), new File(plugin.getDataFolder(), "config.yml"));
            restoreFile(new File(source, "messages.yml"), new File(plugin.getDataFolder(), "messages.yml"));
            restoreFile(new File(source, "points.yml"), new File(plugin.getDataFolder(), "points.yml"));
            File lootSource = new File(source, "loot");
            File lootTarget = new File(plugin.getDataFolder(), "loot");
            if (!lootTarget.exists() && !lootTarget.mkdirs()) {
                return false;
            }
            File[] files = lootSource.listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isFile() && file.getName().toLowerCase(Locale.ROOT).endsWith(".yml")) {
                        restoreFile(file, new File(lootTarget, file.getName()));
                    }
                }
            }
            return true;
        } catch (Throwable exception) {
            plugin.getLogger().warning("恢复备份失败: " + name + " - " + exception.getMessage());
            return false;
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
