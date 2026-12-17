package com.xrsearch.config;

import com.xrsearch.util.Text;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import com.xrsearch.XrSearchContext;

import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 消息管理类。
 * <p>
 * 所有对玩家显示的文本都放在 messages.yml 里，方便服主自行修改。
 * 支持 %player% 这类占位符，也支持 & 与 &#RRGGBB 颜色代码。
 */
public final class Messages {

    private final XrSearchContext plugin;
    private FileConfiguration config;
    private FileConfiguration defaults;
    private String prefix = "&8[&bXrSearch&8] &r";
    /** 已上色的前缀缓存，避免每条消息重复转换 */
    private volatile String coloredPrefix = "";
    /**
     * 无占位符消息的已上色缓存。messages.yml 只在 load() 时变化，
     * 缓存能省掉每次发消息的 replace + 正则扫描；带占位符的消息不缓存。
     */
    private final Map<String, String> coloredCache = new ConcurrentHashMap<String, String>();

    public Messages(XrSearchContext plugin) {
        this.plugin = plugin;
        this.coloredPrefix = Text.color(prefix);
    }

    /** 加载 messages.yml，不存在时释放默认文件 */
    public void load() {
        File file = new File(plugin.getDataFolder(), "messages.yml");
        if (!file.exists()) {
            plugin.saveResource("messages.yml", false);
        }
        config = YamlConfiguration.loadConfiguration(file);
        // 升级包只会在 data 目录缺少 messages.yml 时释放默认文件；
        // 这里额外读取 jar 内默认值，新增消息键在老服上也能直接生效。
        try {
            java.io.InputStream input = plugin.getResource("messages.yml");
            if (input != null) {
                try {
                    defaults = YamlConfiguration.loadConfiguration(
                            new InputStreamReader(input, StandardCharsets.UTF_8));
                } finally {
                    input.close();
                }
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/config/Messages.java:59", t);
            defaults = null;
        }
        prefix = config.getString("prefix",
                defaults == null ? "&8[&bXrSearch&8] &r" : defaults.getString("prefix", "&8[&bXrSearch&8] &r"));
        coloredPrefix = Text.color(prefix);
        coloredCache.clear();
    }

    /** 重载 */
    public void reload() {
        load();
    }

    /** 取原始文本（未上色） */
    public String raw(String path) {
        String value = null;
        if (config != null && config.isSet(path)) {
            value = config.getString(path, path);
        } else if (defaults != null && defaults.isSet(path)) {
            value = defaults.getString(path, path);
        }
        if (value == null) {
            return path;
        }
        // 老版本 data/messages.yml 里可能残留旧命令前缀，读取时自动修正。
        if (("general.unknown-command".equals(path) || "command.list-empty".equals(path))
                && value.contains("/xs")) {
            value = value.replace("/xs", "/xrs");
        }
        return value;
    }

    /**
     * 取带颜色的文本，并替换占位符。
     * 占位符格式：replace("player", "Steve")
     */
    public String get(String path, String... replacements) {
        boolean plain = replacements == null || replacements.length == 0;
        if (plain) {
            String cached = coloredCache.get(path);
            if (cached != null) {
                return cached;
            }
        }
        String value = raw(path);
        if (value == null) {
            value = "";
        }
        if (!plain) {
            for (int i = 0; i + 1 < replacements.length; i += 2) {
                String key = replacements[i] == null ? "" : replacements[i];
                String replacement = replacements[i + 1] == null ? "" : replacements[i + 1];
                if (!key.isEmpty()) {
                    value = value.replace("%" + key + "%", replacement);
                }
            }
        }
        String colored = Text.color(value);
        if (plain) {
            coloredCache.put(path, colored);
        }
        return colored;
    }

    /** 取带前缀的文本 */
    public String prefixed(String path, String... replacements) {
        return coloredPrefix + get(path, replacements);
    }

    /** 向命令发送者发送带前缀的消息 */
    public void send(CommandSender sender, String path, String... replacements) {
        if (sender == null) {
            return;
        }
        String message = prefixed(path, replacements);
        if (!Text.isBlankColored(message)) {
            sender.sendMessage(message);
        }
    }

    /** 发送不带前缀的消息 */
    public void sendRaw(CommandSender sender, String path, String... replacements) {
        if (sender == null) {
            return;
        }
        sender.sendMessage(get(path, replacements));
    }
}
