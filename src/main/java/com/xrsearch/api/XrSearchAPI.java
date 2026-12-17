package com.xrsearch.api;

import com.xrsearch.XrSearch;
import com.xrsearch.loot.LootTable;
import com.xrsearch.loot.RollResult;
import com.xrsearch.search.SearchPoint;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * XrSearch 对外 API。
 * <p>
 * 其它插件可以通过这些静态方法读取战利品表、生成战利品，
 * 或者监听 XrSearchEvent / XrLootEvent 来扩展功能。
 */
public final class XrSearchAPI {

    /** 对外 API 版本；主版本变化才可能移除/改变已有签名。 */
    public static final String API_VERSION = "1.5.44";

    private XrSearchAPI() {
    }

    /** 插件是否已加载 */
    public static boolean isReady() {
        return XrSearch.getInstance() != null && XrSearch.getInstance().isEnabled();
    }

    /** 取一张战利品表 */
    public static LootTable getTable(String name) {
        XrSearch plugin = XrSearch.getInstance();
        return plugin == null ? null : plugin.getLootManager().getTable(name);
    }

    /** 取全部战利品表 */
    public static Collection<LootTable> getTables() {
        XrSearch plugin = XrSearch.getInstance();
        if (plugin == null) {
            return new ArrayList<LootTable>();
        }
        return plugin.getLootManager().getTables();
    }

    /** 按表生成一次战利品（不会自动发放） */
    public static RollResult roll(String tableName, Player player) {
        XrSearch plugin = XrSearch.getInstance();
        if (plugin == null) {
            return new RollResult();
        }
        LootTable table = plugin.getLootManager().getTable(tableName);
        if (table == null) {
            return new RollResult();
        }
        return plugin.getLootManager().getRoller().roll(table, player, plugin.getLootManager());
    }

    /** 取全部搜刮点 */
    public static List<SearchPoint> getPoints() {
        XrSearch plugin = XrSearch.getInstance();
        if (plugin == null) {
            return new ArrayList<SearchPoint>();
        }
        return new ArrayList<SearchPoint>(plugin.getSearchManager().getPoints());
    }
}
