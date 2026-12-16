package com.xrsearch.util;

import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.charset.StandardCharsets;

/**
 * 文件写入工具。
 * <p>
 * 配置/数据文件先写同目录临时文件，再原子替换目标文件。
 * 这样服务器在写盘途中崩溃时，旧文件仍然完整，不会留下半截 YAML。
 */
public final class FileUtil {

    private FileUtil() {
    }

    /** 原子保存文本；供网页编辑器等直接写入 YAML 原文的场景使用。 */
    public static void saveText(String text, File target) throws IOException {
        if (text == null || target == null) {
            throw new IOException("写入内容为空");
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录: " + parent.getAbsolutePath());
        }
        File temp = createTempFile(target, parent);
        try {
            Files.write(temp.toPath(), text.getBytes(StandardCharsets.UTF_8));
            move(temp, target);
        } finally {
            if (temp.exists() && !temp.delete()) {
                temp.deleteOnExit();
            }
        }
    }

    /** 原子保存 YAML；失败时临时文件会被清理。 */
    public static void saveYaml(YamlConfiguration configuration, File target) throws IOException {
        if (configuration == null || target == null) {
            throw new IOException("保存目标为空");
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("无法创建目录: " + parent.getAbsolutePath());
        }
        File temp = createTempFile(target, parent);
        try {
            configuration.save(temp);
            move(temp, target);
        } finally {
            if (temp.exists() && !temp.delete()) {
                temp.deleteOnExit();
            }
        }
    }

    /**
     * File.createTempFile 要求前缀至少 3 个字符。
     * 目标文件名可能是 "a" 这类极短名字；补足前缀后再创建，避免保存直接失败。
     */
    private static File createTempFile(File target, File parent) throws IOException {
        String prefix = target.getName();
        if (prefix.length() < 3) {
            prefix = "xrs-" + prefix;
        }
        return File.createTempFile(prefix + ".", ".tmp", parent == null ? new File(".") : parent);
    }

    private static void move(File temp, File target) throws IOException {
        try {
            Files.move(temp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
