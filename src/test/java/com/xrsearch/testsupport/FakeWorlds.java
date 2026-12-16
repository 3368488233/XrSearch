package com.xrsearch.testsupport;

import org.bukkit.block.Biome;
import org.bukkit.Difficulty;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.inventory.ItemStack;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 测试用世界与方块桩：按坐标保存方块材质，记录掉落的物品。
 * 只覆盖搜刮流程会触碰到的读取/写入方法。
 */
public final class FakeWorlds {

    private final Map<String, World> worlds = new ConcurrentHashMap<String, World>();
    private final Map<String, WorldState> states = new ConcurrentHashMap<String, WorldState>();

    public World world(String name) {
        final String key = name == null ? "" : name;
        World existing = worlds.get(key);
        if (existing != null) {
            return existing;
        }
        final WorldState state = new WorldState(this, key);
        World proxy = (World) Proxy.newProxyInstance(FakeWorlds.class.getClassLoader(),
                new Class<?>[]{World.class}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object self, Method method, Object[] args) {
                        String methodName = method.getName();
                        try {
                            if ("getName".equals(methodName)) return state.name;
                            if ("toString".equals(methodName)) return "FakeWorld(" + state.name + ")";
                            if ("hashCode".equals(methodName)) return Integer.hashCode(state.name.hashCode());
                            if ("equals".equals(methodName)) return Boolean.valueOf(self == args[0]);
                            if ("getBlockAt".equals(methodName)) {
                                if (args != null && args.length == 3) {
                                    return state.block(((Number) args[0]).intValue(),
                                            ((Number) args[1]).intValue(), ((Number) args[2]).intValue());
                                }
                                if (args != null && args.length == 1 && args[0] instanceof Location) {
                                    Location loc = (Location) args[0];
                                    return state.block(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
                                }
                                return null;
                            }
                            if ("getBiome".equals(methodName)) return Biome.PLAINS;
                            if ("getTime".equals(methodName)) return 0L;
                            if ("getFullTime".equals(methodName)) return 0L;
                            if ("hasStorm".equals(methodName)) return Boolean.FALSE;
                            if ("isThundering".equals(methodName)) return Boolean.FALSE;
                            if ("getDifficulty".equals(methodName)) return Difficulty.EASY;
                            if ("getTemperature".equals(methodName)) return 0.8D;
                            if ("getHighestBlockYAt".equals(methodName)) return 64;
                            if ("dropItemNaturally".equals(methodName) || "dropItem".equals(methodName)) {
                                if (args != null && args.length >= 2 && args[1] instanceof ItemStack) {
                                    state.dropped.add(((ItemStack) args[1]).clone());
                                }
                                return null;
                            }
                            if ("isChunkLoaded".equals(methodName)) return Boolean.TRUE;
                            if ("getMaxHeight".equals(methodName)) return 256;
                            if ("getMinHeight".equals(methodName)) return 0;
                        } catch (Throwable ignored) {
                            // 桩实现：异常时退回默认值
                        }
                        return defaultValue(method.getReturnType());
                    }
                });
        worlds.put(key, proxy);
        states.put(key, state);
        return proxy;
    }

    public List<ItemStack> dropped(String worldName) {
        WorldState state = states.get(worldName == null ? "" : worldName);
        if (state == null) {
            return Collections.emptyList();
        }
        synchronized (state.dropped) {
            return new ArrayList<ItemStack>(state.dropped);
        }
    }

    public Material blockType(World world, int x, int y, int z) {
        WorldState state = states.get(world == null ? "" : world.getName());
        if (state == null) {
            return null;
        }
        synchronized (state.blocks) {
            return state.blocks.get(key(x, y, z));
        }
    }

    public void setBlock(World world, int x, int y, int z, Material type) {
        WorldState state = states.get(world == null ? "" : world.getName());
        if (state != null) {
            synchronized (state.blocks) {
                state.blocks.put(key(x, y, z), type);
            }
        }
    }

    public Block block(World world, int x, int y, int z, Material type) {
        WorldState state = states.get(world == null ? "" : world.getName());
        if (state == null) {
            state = new WorldState(this, world == null ? "" : world.getName());
        }
        state.blocks.put(key(x, y, z), type);
        return state.block(x, y, z);
    }

    private static long key(int x, int y, int z) {
        return (((long) x) & 0x1FFFFF) << 42 | (((long) z) & 0x1FFFFF) << 21 | ((long) y & 0x1FFFFF);
    }

    private static final class WorldState {
        final FakeWorlds owner;
        final String name;
        final Map<Long, Material> blocks = new HashMap<Long, Material>();
        final List<ItemStack> dropped = Collections.synchronizedList(new ArrayList<ItemStack>());
        final Map<Long, Block> blockProxies = new HashMap<Long, Block>();

        WorldState(FakeWorlds owner, String name) {
            this.owner = owner;
            this.name = name;
        }

        Block block(final int x, final int y, final int z) {
            final long key = key(x, y, z);
            synchronized (blocks) {
                Block existing = blockProxies.get(key);
                if (existing != null) {
                    return existing;
                }
                Block proxy = (Block) Proxy.newProxyInstance(FakeWorlds.class.getClassLoader(),
                        new Class<?>[]{Block.class}, new BlockHandler(this, x, y, z));
                blockProxies.put(key, proxy);
                return proxy;
            }
        }
    }

    private static final class BlockHandler implements InvocationHandler {
        private final WorldState state;
        private final FakeWorlds owner;
        private final int x;
        private final int y;
        private final int z;

        BlockHandler(WorldState state, int x, int y, int z) {
            this.state = state;
            this.owner = state.owner;
            this.x = x;
            this.y = y;
            this.z = z;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("getWorld".equals(name)) return owner.world(state.name);
            if ("getX".equals(name)) return x;
            if ("getY".equals(name)) return y;
            if ("getZ".equals(name)) return z;
            if ("getLocation".equals(name)) {
                return new Location(owner.world(state.name), x, y, z);
            }
            if ("getType".equals(name)) {
                synchronized (state.blocks) {
                    Material type = state.blocks.get(key(x, y, z));
                    return type == null ? Material.AIR : type;
                }
            }
            if ("setType".equals(name)) {
                Material type = args != null && args.length > 0 && args[0] instanceof Material
                        ? (Material) args[0] : Material.AIR;
                synchronized (state.blocks) {
                    state.blocks.put(key(x, y, z), type);
                }
                return null;
            }
            if ("getTypeId".equals(name)) {
                synchronized (state.blocks) {
                    Material type = state.blocks.get(key(x, y, z));
                    return type == null ? 0 : type.getId();
                }
            }
            if ("getData".equals(name)) return Byte.valueOf((byte) 0);
            if ("setData".equals(name)) return null;
            if ("getRelative".equals(name)) {
                int dx = 0;
                int dy = 0;
                int dz = 0;
                if (args != null && args.length == 3) {
                    dx = ((Number) args[0]).intValue();
                    dy = ((Number) args[1]).intValue();
                    dz = ((Number) args[2]).intValue();
                } else if (args != null && args.length == 1 && args[0] instanceof BlockFace) {
                    BlockFace face = (BlockFace) args[0];
                    dx = face.getModX();
                    dy = face.getModY();
                    dz = face.getModZ();
                }
                return state.block(x + dx, y + dy, z + dz);
            }
            if ("equals".equals(name)) {
                return Boolean.valueOf(proxy == args[0]);
            }
            if ("hashCode".equals(name)) {
                return Integer.hashCode(Long.hashCode(key(x, y, z)));
            }
            if ("toString".equals(name)) {
                return "FakeBlock(" + state.name + ":" + x + "," + y + "," + z + ")";
            }
            return defaultValue(method.getReturnType());
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0D);
        if (type == float.class) return Float.valueOf(0.0F);
        if (type == short.class) return Short.valueOf((short) 0);
        if (type == byte.class) return Byte.valueOf((byte) 0);
        if (type == char.class) return Character.valueOf('\0');
        if (type == List.class) return Collections.emptyList();
        if (type == Material.class) return null;
        return null;
    }
}
