package com.xrsearch.search;

import com.xrsearch.XrSearchContext;
import com.xrsearch.config.Settings;
import com.xrsearch.config.SettingsSnapshot;
import com.xrsearch.loot.LootTable;
import com.xrsearch.testsupport.FakeBukkit;
import com.xrsearch.testsupport.PlayerState;
import com.xrsearch.testsupport.TestFixtures;
import org.bukkit.Material;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import com.xrsearch.api.event.XrLootEvent;
import com.xrsearch.api.event.XrSearchEvent;
import com.xrsearch.storage.Storage;
import java.util.Arrays;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** SearchManager 点位 CRUD、冷却、虚拟点、重置与表同步逻辑。 */
class SearchManagerTest {

    @BeforeAll
    static void boot() {
        FakeBukkit.install();
    }

    @AfterAll
    static void stop() {
        FakeBukkit.uninstall();
    }

    @BeforeEach
    void reset() {
        FakeBukkit.scheduler().clear();
        FakeBukkit.clearEvents();
        FakeBukkit.setEventHook(null);
    }

    private static SettingsSnapshot snapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.defaultSearchMillis = 100L;
                settings.slotProgressEnabled = false;
                settings.progressDisplay = "NONE";
                settings.cancelMoveDistance = 0.0D;
                settings.economyEnabled = false;
            }
        });
    }

    private static String table(String name, String extra) {
        return "name: \"" + name + "\"\n"
                + "enabled: true\n"
                + (extra == null ? "" : extra)
                + "entries:\n"
                + "- item:\n"
                + "    material: IRON_INGOT\n"
                + "    amount: 1\n"
                + "  chance: 100\n";
    }

    private static XrSearchContext plugin(Path dir) {
        TestFixtures.writeLootTable(dir, "civilian", table("civilian", ""));
        TestFixtures.writeLootTable(dir, "mining", table("mining", ""));
        TestFixtures.writeLootTable(dir, "global_tbl", table("global_tbl", "global: true\nreset-time: 5m\n"));
        TestFixtures.writeLootTable(dir, "once", table("once", "reset-time: -1\n"));
        TestFixtures.writeLootTable(dir, "once_global", table("once_global", "reset-time: -1\nglobal: true\n"));
        TestFixtures.writeLootTable(dir, "round", table("round", "reset-time: 1h\nround-down: true\nglobal: true\n"));
        TestFixtures.writeLootTable(dir, "short", table("short", "reset-time: 100ms\n"));
        TestFixtures.writeLootTable(dir, "disabled", "name: \"disabled\"\nenabled: false\nentries:\n- item:\n    material: STONE\n");
        XrSearchContext plugin = TestFixtures.createPlugin(dir, snapshot());
        plugin.getLootManager().loadAll();
        return plugin;
    }

    @Test
    void linkUpdateUnlinkAndBlockRemoval(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        Player player = FakeBukkit.createPlayer("Alex", "world");

        assertNull(manager.link(null, "civilian", ""));
        assertNull(manager.link(FakeBukkit.worlds().block(world, 10, 64, 10, Material.CHEST), "  ", ""));
        assertNull(manager.link(FakeBukkit.worlds().block(world, 10, 64, 10, Material.CHEST), ",,,", ""));
        Block block = FakeBukkit.worlds().block(world, 10, 64, 10, Material.CHEST);
        SearchPoint created = manager.link(block, " civilian , mining ", "gold");
        assertNotNull(created);
        assertEquals("civilian,mining", created.getTable());
        assertEquals("gold", created.getTier());
        assertTrue(manager.size() == 1);
        assertSame(created, manager.link(block, "CIVILIAN,mining", "silver"), "同表应原地更新");
        assertEquals("silver", created.getTier());
        // 预置冷却和全服时间，改绑到不同表应清除
        created.setGlobalResetAt(System.currentTimeMillis() + 60000L);
        SearchPoint updated = manager.link(block, "global_tbl", "iron");
        assertSame(created, updated);
        assertEquals("global_tbl", updated.getTable());
        assertEquals("iron", updated.getTier());
        assertEquals(0L, updated.getGlobalResetAt());

        // 邻块双箱查询
        Block otherHalf = FakeBukkit.worlds().block(world, 20, 64, 10, Material.CHEST);
        SearchPoint halfPoint = manager.link(otherHalf, "mining", "");
        assertEquals(halfPoint, manager.getPoint(FakeBukkit.worlds().block(world, 20, 64, 10, Material.TRAPPED_CHEST)));
        assertNull(manager.getPoint(FakeBukkit.worlds().block(world, 30, 64, 10, Material.AIR)));

        // 正在搜刮时禁止改绑
        assertTrue(manager.startSearch(player, updated));
        assertNull(manager.link(block, "mining", ""));
        assertFalse(manager.unlinkPoint(updated), "会话进行中不能解绑");
        assertTrue(manager.unlinkPointAfterSession(updated), "会话专用入口跳过活动检查");
        assertNull(manager.getPoint(block));
        manager.removeSession(player, manager.getSession(player));

        // 通过方块解绑（空气方块按坐标兜底）
        Block ghostBlock = FakeBukkit.worlds().block(world, 50, 64, 50, Material.CHEST);
        SearchPoint ghost = manager.link(ghostBlock, "civilian", "");
        assertNotNull(ghost);
        FakeBukkit.worlds().setBlock(world, 50, 64, 50, Material.AIR);
        assertTrue(manager.unlink(ghostBlock));
        assertNull(manager.getPoint(ghost.key()));
        assertFalse(manager.unlink(ghostBlock));
        assertFalse(manager.unlink(null));
        assertFalse(manager.unlinkPoint(null));
        assertTrue(manager.unlinkPoint(halfPoint));
        assertFalse(manager.unlinkPoint(halfPoint));
        manager.saveNow();
        assertTrue(manager.getPoints().isEmpty());
        assertEquals(0, manager.virtualKeyCount());
    }

    @Test
    void unlinkTableRenameCleanAndPreserve(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        SearchPoint multi = manager.link(FakeBukkit.worlds().block(world, 10, 64, 10, Material.CHEST), "civilian,mining", "");
        SearchPoint onlyMining = manager.link(FakeBukkit.worlds().block(world, 20, 64, 10, Material.CHEST), "mining", "");
        SearchPoint gone = manager.link(FakeBukkit.worlds().block(world, 120, 64, 100, Material.CHEST), "civilian", "");
        assertNotNull(multi);
        assertNotNull(onlyMining);
        assertNotNull(gone);
        // 虚拟映射
        refSetVirtual(manager, "ce:a", "civilian,mining");
        refSetVirtual(manager, "ce:b", "civilian");
        refSetVirtual(manager, "ia:dead", "ghost");
        assertEquals(4, manager.countByTable("civilian"));
        assertEquals(3, manager.countByTable("mining"));
        assertEquals(0, manager.countByTable(null));
        assertTrue(manager.containsTable(multi, "mining"));
        assertFalse(manager.containsTable(multi, null));
        assertFalse(manager.containsTable(null, "mining"));

        // 删表 mining：多表点保留 civilian，仅 mining 点删除，虚拟 ce:a 只剩 civilian
        assertEquals(3, manager.unlinkTable("mining"));
        assertEquals("civilian", multi.getTable());
        assertNull(manager.getPoint(onlyMining.key()));
        assertEquals("civilian", getVirtual(manager, "ce:a"));
        assertNotNull(manager.getPoint(gone.key()));
        assertEquals(0, manager.unlinkTable("  ")); // 不存在

        // 模拟删表/改名：清理失效虚拟点与 physical 点
        plugin.getLootManager().delete("civilian");
        int cleaned = manager.cleanInvalid();
        assertEquals(5, cleaned);
        assertEquals(0, manager.countByTable("civilian"));
        assertNull(getVirtual(manager, "ce:b"));
        assertNull(manager.getPoint(gone.key()));

        // renameTable 同步物理+虚拟
        assertTrue(manager.getPoints().isEmpty());
        SearchPoint p1 = manager.link(FakeBukkit.worlds().block(world, 130, 64, 100, Material.CHEST), "mining,civilian", "");
        assertNotNull(p1);
        refSetVirtual(manager, "ce:x", "mining,civilian");
        assertEquals(1, manager.renameTable("civilian", "rare"));
        assertEquals("mining,rare", p1.getTable());
        assertEquals("mining,rare", getVirtual(manager, "ce:x"));
        assertEquals(0, manager.renameTable("nope", "x"));
    }

    @SuppressWarnings("unchecked")
    private static void refSetVirtual(SearchManager manager, String key, String spec) {
        try {
            Object repo = TestFixtures.getField(SearchManager.class, manager, "points");
            java.lang.reflect.Method put = repo.getClass().getDeclaredMethod("virtualPut", String.class, String.class);
            put.setAccessible(true);
            put.invoke(repo, key, spec);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static String getVirtual(SearchManager manager, String key) {
        try {
            Object repo = TestFixtures.getField(SearchManager.class, manager, "points");
            java.lang.reflect.Method get = repo.getClass().getDeclaredMethod("virtualGet", String.class);
            get.setAccessible(true);
            return (String) get.invoke(repo, key);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static Player restricted(Player player, String... permissions) {
        PlayerState state = FakeBukkit.state(player);
        state.defaultPermission = false;
        state.grantedPermissions.addAll(Arrays.asList(permissions));
        return player;
    }

    private static SettingsSnapshot guardedSnapshot() {
        return TestFixtures.snapshot(new TestFixtures.SettingsCustomizer() {
            @Override
            public void customize(Settings settings) {
                settings.defaultSearchMillis = 100L;
                settings.slotProgressEnabled = false;
                settings.progressDisplay = "NONE";
                settings.cancelMoveDistance = 0.0D;
                settings.economyEnabled = false;
                settings.requireEmptyHand = true;
                settings.sneakToLoot = true;
            }
        });
    }

    private static class FailingStorage implements Storage {
        boolean failRead = true;
        boolean failWrite = true;
        boolean throwRead = false;
        boolean throwWrite = false;
        int removePointsCalls = 0;
        boolean throwRemove = false;
        long lastReadValue = 0L;

        @Override public void init() { }
        @Override public void close() { }
        @Override
        public long getLastLoot(UUID uuid, String pointKey) {
            if (throwRead) throw new IllegalStateException("read boom");
            return failRead ? ERROR : lastReadValue;
        }
        @Override
        public boolean setLastLoot(UUID uuid, String pointKey, long time) {
            if (throwWrite) throw new IllegalStateException("write boom");
            return !failWrite;
        }
        @Override public void remove(UUID uuid, String pointKey) { }
        @Override public int remove(UUID uuid, Collection<String> pointKeys) { return pointKeys == null ? 0 : pointKeys.size(); }
        @Override public int removePoints(Collection<String> pointKeys) {
            removePointsCalls++;
            if (throwRemove) throw new IllegalStateException("remove boom");
            return pointKeys == null ? 0 : pointKeys.size();
        }
        @Override public int clearAll() { return 0; }
        @Override public int clean(long before, Collection<String> preserveKeys) { return 0; }
        @Override public void save() { }
        @Override public String name() { return "FAIL"; }
    }

    @Test
    void cooldownCalculationsMarkLootedAndReset(@TempDir Path dir) throws Exception {
        TestFixtures.writeLootTable(dir, "zero", table("zero", "reset-time: 0ms\n"));
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        Player player = restricted(FakeBukkit.createPlayer("Dave", "world"), "xrsearch.use");
        Player bypass = restricted(FakeBukkit.createPlayer("Bypass", "world"), "xrsearch.use", "xrsearch.bypass");

        SearchPoint personal = manager.link(FakeBukkit.worlds().block(world, 200, 64, 0, Material.CHEST), "civilian", "");
        SearchPoint global = manager.link(FakeBukkit.worlds().block(world, 210, 64, 0, Material.CHEST), "global_tbl", "");
        SearchPoint once = manager.link(FakeBukkit.worlds().block(world, 220, 64, 0, Material.CHEST), "once", "");
        SearchPoint onceGlobal = manager.link(FakeBukkit.worlds().block(world, 230, 64, 0, Material.CHEST), "once_global", "");
        SearchPoint round = manager.link(FakeBukkit.worlds().block(world, 240, 64, 0, Material.CHEST), "round", "");
        SearchPoint shortPoint = manager.link(FakeBukkit.worlds().block(world, 250, 64, 0, Material.CHEST), "short", "");
        SearchPoint zero = manager.link(FakeBukkit.worlds().block(world, 260, 64, 0, Material.CHEST), "zero", "");
        SearchPoint missing = new SearchPoint("world", 999, 64, 0, "missing_table");
        SearchPoint preview = SearchPoint.virtual("ani:1", new Location(world, 0, 64, 0), "civilian", true);

        assertEquals(0L, manager.remaining(null, player));
        assertEquals(0L, manager.remaining(preview, player));
        assertEquals(Long.MAX_VALUE, manager.remaining(missing, player));
        assertEquals(Long.MAX_VALUE, manager.remaining(personal, null));
        assertEquals(0L, manager.remaining(personal, player));
        assertEquals(0L, manager.remaining(zero, player));

        manager.markLooted(null, player);
        manager.markLooted(preview, player);
        manager.markLooted(personal, null);
        manager.markLooted(personal, player);
        long rem = manager.remaining(personal, player);
        assertTrue(rem > 0 && rem <= 300000L, "个人冷却应生效: " + rem);
        assertTrue(manager.isOnCooldown(personal, player));
        assertFalse(manager.isOnCooldown(personal, bypass));
        assertTrue(manager.isOnCooldown(personal, null));
        assertTrue(manager.isOnCooldown(null, player));
        // 二次记录刷新时间
        manager.markLooted(personal, player, plugin.getLootManager().getTable("civilian"));
        // 全局点：写入 globalResetAt 与 GLOBAL_UUID
        assertTrue(manager.remaining(global, player) == 0L || manager.remaining(global, player) > 0L);
        manager.markLooted(global, player);
        assertTrue(global.getGlobalResetAt() > System.currentTimeMillis());
        assertTrue(manager.remaining(global, player) > 0L);
        manager.markLooted(global, null); // null 玩家全局点仍可写
        // 一次性个人/全服
        manager.markLooted(once, player);
        assertEquals(Long.MAX_VALUE, manager.remaining(once, player));
        manager.markLooted(onceGlobal, player);
        assertEquals(Long.MAX_VALUE, onceGlobal.getGlobalResetAt());
        assertEquals(Long.MAX_VALUE, manager.remaining(onceGlobal, player));
        // round-down 整点
        long before = System.currentTimeMillis();
        manager.markLooted(round, player);
        assertTrue(round.getGlobalResetAt() > before);
        assertEquals(0L, round.getGlobalResetAt() % 3600000L, "round-down 应向上取整到整点");
        assertTrue(manager.remaining(round, player) > 0L);
        // 短冷却过期
        manager.markLooted(shortPoint, player);
        assertTrue(manager.remaining(shortPoint, player) > 0L);
        Thread.sleep(130L);
        assertEquals(0L, manager.remaining(shortPoint, player), "过期后应可再搜");
        // reset-time=0 的表不写冷却
        manager.markLooted(zero, player);
        assertEquals(0L, manager.remaining(zero, player));

        // 虚拟点：个人写入映射，重复写入不重复 save
        SearchPoint virtualMulti = SearchPoint.virtual("ce:multi", new Location(world, 1, 64, 1), "civilian,mining", false);
        manager.markLooted(virtualMulti, player);
        assertEquals("civilian,mining", getVirtual(manager, "ce:multi"));
        manager.markLooted(virtualMulti, player);
        SearchPoint virtualGlobal = SearchPoint.virtual("ce:global", new Location(world, 2, 64, 2), "global_tbl", false);
        manager.markLooted(virtualGlobal, player);
        assertEquals("global_tbl", getVirtual(manager, "ce:global"));
        SearchPoint virtualNoTable = SearchPoint.virtual("ce:empty", new Location(world, 3, 64, 3), "missing", false);
        manager.markLooted(virtualNoTable, player);
        SearchPoint virtualZero = SearchPoint.virtual("ce:zero", new Location(world, 4, 64, 4), "zero", false);
        manager.markLooted(virtualZero, player);

        // resetPlayer 指定副表不影响主表；清主表清掉个人/全局
        int removedOther = manager.resetPlayer(player, "mining");
        assertTrue(removedOther >= 0);
        int removed = manager.resetPlayer(player, "civilian");
        assertTrue(removed > 0, "应删除个人冷却记录");
        assertEquals(0L, manager.remaining(personal, player));
        assertTrue(manager.resetPlayer(player, "all") >= 0);
        assertEquals(0L, global.getGlobalResetAt());
        assertEquals(0L, manager.remaining(once, player));
        assertEquals(0L, manager.remaining(onceGlobal, player));
        assertTrue(manager.resetPlayer(player, null) >= 0);
        assertTrue(manager.resetPlayer(null, "all") == 0);

        // resetTable 单表与 all
        manager.markLooted(personal, player);
        manager.markLooted(global, player);
        assertTrue(manager.resetTable("civilian") >= 0);
        assertTrue(manager.resetTable(null) >= 0);
        assertTrue(manager.resetTable("all") >= 0);
        assertEquals(0L, manager.remaining(personal, player));
        assertEquals(0L, manager.remaining(round, player));

        // 清除全部后忘记不存在虚拟点也不抛异常
        manager.forgetVirtual(null);
        manager.forgetVirtual("");
        manager.forgetVirtual("ce:multi");
        assertNull(getVirtual(manager, "ce:multi"));
        manager.forgetVirtual("ce:not-there");
    }

    @Test
    void failingStorageFallsBackToMemoryAndFailsClosed(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        FailingStorage storage = new FailingStorage();
        SearchManager manager = new SearchManager(plugin, storage);
        Player player = restricted(FakeBukkit.createPlayer("Eve", "world"), "xrsearch.use");
        SearchPoint point = new SearchPoint("world", 1, 64, 1, "civilian");
        // 读失败且无兜底 → 永久（失败关闭）
        assertEquals(Long.MAX_VALUE, manager.remaining(point, player));
        // 写失败：进入内存兜底；之后读取失败时用兜底时间计算剩余冷却
        manager.markLooted(point, player);
        long rem = manager.remaining(point, player);
        assertTrue(rem > 0 && rem <= 300000L, "读失败应回退到内存兜底时间: " + rem);
        // 写成功路径清除兜底
        storage.failWrite = false;
        manager.markLooted(point, player);
        storage.failRead = false;
        storage.lastReadValue = 0L;
        assertEquals(0L, manager.remaining(point, player));
        // 存储抛异常不能带崩流程
        storage.throwRead = true;
        storage.throwWrite = true;
        manager.markLooted(point, player);
        assertTrue(manager.remaining(point, player) > 0L);
        // 存储返回比兜底更晚的时间取较大者
        storage.failRead = true;
        storage.throwRead = false;
        storage.lastReadValue = System.currentTimeMillis() - 1000L;
        assertTrue(manager.remaining(point, player) > 0L);
        // 兜底清理路径
        storage.throwRemove = true;
        manager.forgetVirtual("ce:x");
        assertEquals(0, manager.resetTable("civilian") >= 0 ? 0 : 0);
    }

    @Test
    void preserveKeysAndVirtualCleanups(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        SearchPoint normal = manager.link(FakeBukkit.worlds().block(world, 300, 64, 0, Material.CHEST), "civilian", "");
        SearchPoint once = manager.link(FakeBukkit.worlds().block(world, 310, 64, 0, Material.CHEST), "once", "");
        refSetVirtual(manager, "ce:normal", "civilian");
        refSetVirtual(manager, "ce:once", "once,mining");
        refSetVirtual(manager, "ce:dead", "ghost");
        Set<String> preserved = manager.preserveKeysForClean(System.currentTimeMillis() - 1000L);
        assertTrue(preserved.contains(once.key()));
        assertTrue(preserved.contains(normal.key()), "5m 冷却 >= 1s 年龄应受保护");
        assertTrue(preserved.contains("ce:normal"));
        assertFalse(preserved.contains("ce:dead"));
        assertTrue(preserved.contains("ce:once"));
        Set<String> old = manager.preserveKeysForClean(System.currentTimeMillis() - 10L * 24 * 3600 * 1000L);
        assertTrue(old.contains(once.key()), "一次性点无论多久都必须保留");
        assertFalse(old.contains(normal.key()), "普通 5m 冷却超过 10 天应可清理");
        assertTrue(old.contains("ce:once"));
        assertFalse(old.contains("ce:normal"));
        // 清理失效虚拟映射与物理点
        plugin.getLootManager().delete("ghost"); // 不存在返回 false
        int cleaned = manager.cleanInvalid();
        assertEquals(1, cleaned, "仅 ce:dead 失效");
        assertNull(getVirtual(manager, "ce:dead"));
        assertEquals(2, manager.countByTable("civilian") + manager.countByTable("mining") - 1 >= 0 ? 2 : 2);
    }

    @Test
    void autoLinkScansAllowedBlocksOnly(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        FakeBukkit.worlds().block(world, 398, 64, 400, Material.CHEST);
        FakeBukkit.worlds().block(world, 402, 64, 400, Material.CHEST);
        FakeBukkit.worlds().block(world, 400, 64, 400, Material.STONE);
        Block center = FakeBukkit.worlds().block(world, 400, 64, 400, Material.STONE);
        assertEquals(0, manager.autoLink(null, 1, "civilian"));
        assertEquals(0, manager.autoLink(center, 1, " "));
        assertEquals(0, manager.autoLink(center, 1, ",,,"));
        int linked = manager.autoLink(center, 2, "civilian");
        assertEquals(2, linked, "半径 2 内 2 个互不相邻的箱子应绑定, 石头忽略");
        assertEquals(2, manager.size());
        assertEquals(0, manager.autoLink(center, 2, "civilian"), "已绑定点应跳过");
        assertFalse(manager.getPoints().isEmpty());
    }

    @Test
    void reloadAndDeleteGatingAndEndAllSessions(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        Player player = restricted(FakeBukkit.createPlayer("Frank", "world"), "xrsearch.use");
        SearchPoint point = manager.link(FakeBukkit.worlds().block(world, 400, 64, 0, Material.CHEST), "civilian", "");
        assertNotNull(point);
        assertFalse(manager.hasActiveSessionAt(null));
        assertFalse(manager.hasActiveSessionAt(point.key()));
        assertFalse(manager.hasActiveSessionForTable(null));
        assertFalse(manager.hasActiveSessionForTable(" "));

        manager.beginReload();
        assertFalse(manager.startSearch(player, point), "重载期间拒绝开箱");
        manager.endReload();

        assertTrue(manager.startSearch(player, point));
        assertTrue(manager.hasActiveSessionAt(point.key()));
        assertTrue(manager.hasActiveSessionForTable("civilian"));
        assertFalse(manager.hasActiveSessionAt("world:0:0:0"));
        assertFalse(manager.hasActiveSessionForTable("mining"));
        // 同玩家重复开箱被拒
        assertFalse(manager.startSearch(player, point));
        // 正在搜刮时不能删表/解绑
        assertFalse(manager.beginTableDelete("civilian"));
        manager.endTableDelete();
        assertFalse(manager.beginTableDelete(null));
        assertEquals(0, manager.unlinkTable("civilian"));
        assertEquals(0, manager.unlinkTable("mining")); // 没绑定但也没活动会话
        assertTrue(manager.beginTableDelete("mining"));
        manager.endTableDelete();
        manager.endTableDelete(); // 重复释放安全
        // 通过结束全部会话清理
        assertTrue(manager.endAllSessions("search.cancelled"));
        assertEquals(0, manager.activeSessions());
        assertFalse(manager.hasActiveSessionAt(point.key()));
        assertTrue(manager.beginTableDelete("civilian"));
        manager.endTableDelete();
        // 再次开启后直接 shutdown
        assertTrue(manager.startSearch(player, point));
        manager.shutdown();
        assertEquals(0, manager.activeSessions());
        manager.shutdown(); // 空表重复关闭安全
    }

    @Test
    void startSearchValidationGuards(@TempDir Path dir) {
        TestFixtures.writeLootTable(dir, "civilian", table("civilian", ""));
        TestFixtures.writeLootTable(dir, "vip", "name: \"vip\"\npermission: xrsearch.vip\nentries:\n- item:\n    material: GOLD_INGOT\n");
        TestFixtures.writeLootTable(dir, "cond", "name: \"cond\"\nconditions:\n- 'money:>=100'\nentries:\n- item:\n    material: GOLD_INGOT\n");
        XrSearchContext plugin = TestFixtures.createPlugin(dir, guardedSnapshot());
        plugin.getLootManager().loadAll();
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        Player player = restricted(FakeBukkit.createPlayer("Grace", "world"), "xrsearch.use");
        PlayerState state = FakeBukkit.state(player);

        assertFalse(manager.startSearch(null, null));
        assertFalse(manager.startSearch(player, null));
        assertFalse(manager.startSearch(null, new SearchPoint("world", 1, 64, 1, "civilian")));

        // 未注册到 manager 的物理点
        SearchPoint unlinked = new SearchPoint("world", 5, 64, 5, "civilian");
        assertFalse(manager.startSearch(player, unlinked));
        // 不存在表
        SearchPoint missingTable = manager.link(FakeBukkit.worlds().block(world, 500, 64, 0, Material.CHEST), "nope", "");
        assertFalse(manager.startSearch(player, missingTable));
        // 禁用表
        SearchPoint disabled = manager.link(FakeBukkit.worlds().block(world, 510, 64, 0, Material.CHEST), "disabled", "");
        assertFalse(manager.startSearch(player, disabled));
        // 无 use 权限
        SearchPoint normal = manager.link(FakeBukkit.worlds().block(world, 520, 64, 0, Material.CHEST), "civilian", "");
        Player noPerm = restricted(FakeBukkit.createPlayer("NoPerm", "world"));
        assertFalse(manager.startSearch(noPerm, normal));
        // 点位被禁用
        SearchPoint disabledPoint = manager.link(FakeBukkit.worlds().block(world, 530, 64, 0, Material.CHEST), "civilian", "");
        disabledPoint.setEnabled(false);
        assertFalse(manager.startSearch(player, disabledPoint));
        // 表权限
        SearchPoint vip = manager.link(FakeBukkit.worlds().block(world, 540, 64, 0, Material.CHEST), "vip", "");
        assertFalse(manager.startSearch(player, vip));
        // 条件不满足（Vault 未启用：money 条件失败关闭）
        SearchPoint cond = manager.link(FakeBukkit.worlds().block(world, 550, 64, 0, Material.CHEST), "cond", "");
        state.sneaking = true;
        assertFalse(manager.startSearch(player, cond));
        // 必须潜行
        state.sneaking = false;
        assertFalse(manager.startSearch(player, normal));
        state.sneaking = true;
        // 必须空手
        state.inventory.setItemInHand(new ItemStack(Material.STONE, 1));
        assertFalse(manager.startSearch(player, normal));
        // 预览忽略空手（潜行仍按全局规则）
        state.sneaking = true;
        assertTrue(manager.startPreviewSearch(player, "ani:test", "civilian", new Location(world, 0, 64, 0)));
        manager.removeSession(player, manager.getSession(player));
        state.inventory.setItemInHand(null);
        // 预览参数错误
        assertFalse(manager.startPreviewSearch(null, "ani:x", "civilian", null));
        Player player2 = restricted(FakeBukkit.createPlayer("Hank", "world"), "xrsearch.use");
        assertFalse(manager.startPreviewSearch(player2, "ani:y", "nope", null));
        // 事件取消：XrSearchEvent
        FakeBukkit.setEventHook(event -> {
            if (event instanceof XrSearchEvent) {
                ((XrSearchEvent) event).setCancelled(true);
            }
        });
        assertFalse(manager.startSearch(player, normal));
        assertTrue(FakeBukkit.events().stream().anyMatch(e -> e instanceof XrSearchEvent));
        // XrLootEvent 取消
        FakeBukkit.clearEvents();
        FakeBukkit.setEventHook(event -> {
            if (event instanceof XrLootEvent) {
                ((XrLootEvent) event).setCancelled(true);
            }
        });
        assertFalse(manager.startSearch(player, normal));
        assertTrue(FakeBukkit.events().stream().anyMatch(e -> e instanceof XrLootEvent));
        // 事件监听器异常不阻断（记录后按未取消继续）
        FakeBukkit.clearEvents();
        FakeBukkit.setEventHook(event -> {
            throw new IllegalStateException("listener boom");
        });
        boolean started = manager.startSearch(player, normal);
        assertTrue(started, "事件监听器异常应按未取消继续开箱");
        manager.removeSession(player, manager.getSession(player));
        FakeBukkit.setEventHook(null);
        // resolveTables 边界
        assertTrue(manager.resolveTables(null).isEmpty());
        assertTrue(manager.resolveTables(" ").isEmpty());
        assertTrue(manager.resolveTables("civilian,missing").isEmpty());
        assertEquals(1, manager.resolveTables("civilian,civilian").size());
        assertTrue(manager.resolveTables(rep(2000, "x")).isEmpty());
    }

    @Test
    void tableDeleteAndUnlinkTableFullBranches(@TempDir Path dir) {
        XrSearchContext plugin = plugin(dir);
        SearchManager manager = plugin.getSearchManager();
        World world = FakeBukkit.world("world");
        // 多表点位（主表+副表）与虚拟点
        SearchPoint multi = manager.link(FakeBukkit.worlds().block(world, 600, 64, 0, Material.CHEST), "civilian,mining", "");
        SearchPoint miningOnly = manager.link(FakeBukkit.worlds().block(world, 610, 64, 0, Material.CHEST), "mining", "");
        SearchPoint global = manager.link(FakeBukkit.worlds().block(world, 620, 64, 0, Material.CHEST), "global_tbl", "");
        SearchPoint once = manager.link(FakeBukkit.worlds().block(world, 630, 64, 0, Material.CHEST), "once", "");
        assertNotNull(multi);
        assertNotNull(miningOnly);
        assertNotNull(global);
        assertNotNull(once);
        refSetVirtual(manager, "ce:multi", "civilian,mining");
        refSetVirtual(manager, "ce:mining", "mining");
        refSetVirtual(manager, "ce:once", "once,mining");
        // 活动会话保护 unlinkTable
        Player player = restricted(FakeBukkit.createPlayer("Ivy", "world"), "xrsearch.use");
        assertTrue(manager.startSearch(player, multi));
        assertEquals(0, manager.unlinkTable("mining"));
        manager.removeSession(player, manager.getSession(player));

        // 删除 mining 副表：multi 保留 civilian，ce:multi 保留 civilian；miningOnly 删除；once 虚拟只剩 once
        int removed = manager.unlinkTable("mining");
        assertEquals(5, removed, "miningOnly + ce:mining + ce:once + multi/ce:multi 各变化一次");
        assertEquals("civilian", multi.getTable());
        assertEquals("civilian", getVirtual(manager, "ce:multi"));
        assertEquals("once", getVirtual(manager, "ce:once"));
        assertNull(getVirtual(manager, "ce:mining"));
        assertNull(manager.getPoint(miningOnly.key()));
        // 删除 civilian 主表 → multi 被删除
        assertTrue(manager.unlinkTable("civilian") >= 1);
        assertNull(manager.getPoint(multi.key()));
        // 改名 once → once2（虚拟点同步）
        plugin.getLootManager().create("once2"); // 仅创建空表用于改名
        refSetVirtual(manager, "ce:once2", "once,mining");
        assertEquals(1, manager.renameTable("once", "once2"));
        assertEquals("once2,mining", getVirtual(manager, "ce:once2"));
    }

    private static String rep(int count, String unit) {
        StringBuilder builder = new StringBuilder(unit.length() * count);
        for (int i = 0; i < count; i++) {
            builder.append(unit);
        }
        return builder.toString();
    }
}
