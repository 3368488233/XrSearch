package com.xrsearch.testsupport;

import com.xrsearch.XrSearchContext;
import com.xrsearch.storage.Storage;
import com.xrsearch.config.Messages;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.loot.LootManager;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SlotProgress;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

/**
 * 测试夹具：用实现 XrSearchContext 的测试宿主驱动真实模块，不依赖 JavaPlugin 或 Unsafe。
 * 目的是让 SearchManager / SearchSession 的真实生产代码路径在纯 JVM 测试里可运行，
 * 不引入 MockBukkit 或改变主模块依赖。
 */
public final class TestFixtures {

    private TestFixtures() {
    }

    /** 创建一份默认适合测试的配置快照（不走 config.yml）。 */
    public static SettingsSnapshot snapshot() {
        return snapshot(new SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                // 默认即可
            }
        });
    }

    public interface SettingsCustomizer {
        void customize(Settings settings);
    }

    public static SettingsSnapshot snapshot(SettingsCustomizer customizer) {
        Settings settings = new Settings(null);
        settings.progressDisplay = "XP";
        settings.particlesEnabled = false;
        settings.cancelMoveDistance = 0.0D;
        settings.sounds.clear();
        settings.allowedBlocks.addAll(EnumSet.of(Material.CHEST, Material.TRAPPED_CHEST));
        settings.qualitySpeeds.clear();
        settings.speedPermissions.clear();
        settings.autoCollect = false;
        settings.requireEmptyHand = false;
        settings.sneakToLoot = false;
        settings.slotProgressEnabled = true;
        settings.closeAction = "AUTO";
        settings.globalLootEnabled = false;
        if (customizer != null) {
            customizer.customize(settings);
        }
        try {
            Constructor<SettingsSnapshot> constructor = SettingsSnapshot.class.getDeclaredConstructor(
                    JavaPlugin.class, Settings.class);
            constructor.setAccessible(true);
            return constructor.newInstance(null, settings);
        } catch (Throwable failure) {
            throw new IllegalStateException("无法构造 SettingsSnapshot", failure);
        }
    }

    /** 创建完整的测试宿主：临时数据目录 + 真实 Messages/SlotProgress/LootManager/SearchManager（默认 YAML 存储）。 */
    public static XrSearchContext createPlugin(Path dataFolder, SettingsSnapshot snapshot) {
        return createPlugin(dataFolder, snapshot, null);
    }

    public static XrSearchContext createPlugin(Path dataFolder, SettingsSnapshot snapshot, LootConfigurer lootConfigurer) {
        try {
            Files.createDirectories(dataFolder);
            Files.createDirectories(dataFolder.resolve("loot"));
            Files.write(dataFolder.resolve(".defaults-version"), "test".getBytes(StandardCharsets.UTF_8));
            TestHost host = new TestHost(dataFolder.toFile(), snapshot);
            if (lootConfigurer != null) {
                lootConfigurer.configure(host.lootManager);
            }
            com.xrsearch.storage.YamlStorage storage = new com.xrsearch.storage.YamlStorage(host);
            storage.init();
            host.storage = storage;
            host.searchManager = new SearchManager(host, storage);
            return host;
        } catch (Throwable failure) {
            throw new IllegalStateException("无法创建测试插件", failure);
        }
    }

    public interface LootConfigurer {
        void configure(LootManager lootManager);
    }

    /** 给测试宿主挂载已启动的网页编辑器实例，供命令权限/脱敏测试使用。 */
    public static void attachWebEditor(XrSearchContext plugin, com.xrsearch.web.WebEditorServer server) {
        try {
            setField(plugin.getClass(), plugin, "webEditor", server);
        } catch (Throwable failure) {
            throw new IllegalStateException("无法挂载测试网页编辑器", failure);
        }
    }

    /** 使用 H2 内存库创建测试插件（验证 SQL 存储 + 搜刮管理器协作）。 */
    public static XrSearchContext createPluginWithH2(Path dataFolder, SettingsSnapshot snapshot) {
        XrSearchContext plugin = createPlugin(dataFolder, snapshot);
        try {
            Method forTesting = com.xrsearch.storage.SqlStorage.class.getDeclaredMethod("forTesting",
                    java.util.logging.Logger.class, File.class, String.class, String.class, String.class,
                    String.class, int.class);
            forTesting.setAccessible(true);
            com.xrsearch.storage.SqlStorage storage = (com.xrsearch.storage.SqlStorage) forTesting.invoke(null,
                    plugin.getLogger(), dataFolder.toFile(),
                    "jdbc:h2:mem:xrs_" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE",
                    "sa", "", "test_", 2);
            storage.init();
            setField(TestHost.class, plugin, "storage", storage);
            SearchManager searchManager = new SearchManager(plugin, storage);
            setField(TestHost.class, plugin, "searchManager", searchManager);
            return plugin;
        } catch (Throwable failure) {
            throw new IllegalStateException("无法创建 H2 测试插件", failure);
        }
    }

    /** 纯测试宿主：实现 XrSearchContext，不继承 JavaPlugin，因此不需要 PluginClassLoader/Unsafe。 */
    private static final class TestHost implements XrSearchContext {
        private final File dataFolder;
        private final java.util.logging.Logger logger = java.util.logging.Logger.getLogger("XrSearchTest");
        private final SettingsSnapshot settings;
        private final Messages messages;
        private final SlotProgress slotProgress;
        private final LootManager lootManager;
        private final PluginDescriptionFile description =
                new PluginDescriptionFile("XrSearch", "1.5.43", "com.xrsearch.XrSearch");
        private Storage storage;
        private SearchManager searchManager;
        private com.xrsearch.web.WebEditorServer webEditor;

        TestHost(File dataFolder, SettingsSnapshot settings) {
            this.dataFolder = dataFolder;
            this.settings = settings;
            this.messages = new Messages(this);
            this.slotProgress = new SlotProgress(this);
            this.lootManager = new LootManager(this);
        }

        @Override public SettingsSnapshot getSettings() { return settings; }
        @Override public Messages getMessages() { return messages; }
        @Override public SlotProgress getSlotProgress() { return slotProgress; }
        @Override public LootManager getLootManager() { return lootManager; }
        @Override public Storage getStorage() { return storage; }
        @Override public SearchManager getSearchManager() { return searchManager; }
        @Override public com.xrsearch.web.WebEditorServer getWebEditor() { return webEditor; }
        @Override public java.util.logging.Logger getLogger() { return logger; }
        @Override public File getDataFolder() { return dataFolder; }
        @Override public PluginDescriptionFile getDescription() { return description; }
        @Override public void closeEditorViews() { }

        @Override
        public InputStream getResource(String path) {
            return TestFixtures.class.getClassLoader().getResourceAsStream(path);
        }

        @Override
        public void saveResource(String path, boolean replace) {
            File target = new File(dataFolder, path);
            if (target.exists() && !replace) {
                return;
            }
            InputStream input = getResource(path);
            if (input == null) {
                return;
            }
            try {
                File parent = target.getParentFile();
                if (parent != null && !parent.exists()) {
                    parent.mkdirs();
                }
                Files.copy(input, target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (Exception failure) {
                throw new IllegalStateException("无法释放资源 " + path, failure);
            } finally {
                try {
                    input.close();
                } catch (Exception ignored) {
                    // 忽略
                }
            }
        }
    }

    public static void setField(Class<?> owner, Object target, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    public static Object getField(Class<?> owner, Object target, String name) throws Exception {
        // 大类拆分后字段可能声明在父类（如 SearchManagerDataLayer），沿继承链查找。
        Class<?> type = owner;
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    /** 写一张最小战利品表 yml 并加载。 */
    public static void writeLootTable(Path dataFolder, String name, String yaml) {
        try {
            Path lootDir = dataFolder.resolve("loot");
            Files.createDirectories(lootDir);
            Files.write(lootDir.resolve(name + ".yml"), yaml.getBytes(StandardCharsets.UTF_8));
        } catch (Exception failure) {
            throw new IllegalStateException("无法写入战利品表", failure);
        }
    }

    /** 构造一个简单的单条目战利品表 yml：固定出 1 个指定物品，搜索耗时可按参数控制。 */
    public static String simpleTable(String name, Material item, int searchMillis) {
        return "name: \"" + name + "\"\n"
                + "enabled: true\n"
                + "search-time: " + searchMillis + "ms\n"
                + "entries:\n"
                + "- item:\n"
                + "    material: " + item.name() + "\n"
                + "    amount: 1\n"
                + "  chance: 100\n"
                + "  weight: 1\n";
    }
}
