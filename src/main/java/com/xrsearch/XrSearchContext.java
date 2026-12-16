package com.xrsearch;

import com.xrsearch.config.Messages;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.loot.LootManager;
import com.xrsearch.search.SearchManager;
import com.xrsearch.search.SlotProgress;
import com.xrsearch.storage.Storage;
import org.bukkit.plugin.PluginDescriptionFile;

import java.io.File;
import java.io.InputStream;
import java.util.logging.Logger;

/**
 * 插件宿主能力的最小抽象。
 * <p>
 * 生产环境由 {@link XrSearch}（JavaPlugin）实现；测试环境可提供不依赖
 * PluginClassLoader 的纯内存实现，避免通过 Unsafe 绕过构造器。
 * 只暴露各模块实际需要的配置、日志、资源与管理器访问，不扩大为通用服务定位器。
 */
public interface XrSearchContext {

    SettingsSnapshot getSettings();

    Messages getMessages();

    SlotProgress getSlotProgress();

    LootManager getLootManager();

    Storage getStorage();

    SearchManager getSearchManager();

    Logger getLogger();

    File getDataFolder();

    InputStream getResource(String path);

    void saveResource(String path, boolean replace);

    PluginDescriptionFile getDescription();

    void closeEditorViews();
}
