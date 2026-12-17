package com.xrsearch.loot;

import com.xrsearch.hook.VaultHook;
import com.xrsearch.util.Text;
import org.bukkit.GameMode;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Locale;
import com.xrsearch.hook.PlaceholderHook;

/**
 * 条件判定器。
 * <p>
 * 战利品表可以设置若干条件，只有全部满足时才能搜刮。
 * 支持的条件写法（写在表的 conditions 列表里）：
 * <pre>
 * permission:xrsearch.vip      需要权限
 * !permission:xrsearch.banned  不需要某权限
 * world:world                  只在指定世界
 * y:0-60                       高度范围，也支持 y:>=60 / y:<20
 * time:day / time:night        白天 / 夜晚
 * weather:clear / rain         天气
 * gamemode:survival            游戏模式
 * biome:PLAINS,DESERT          生物群系（逗号分隔）
 * money:>=100                  余额要求（需要 Vault）
 * placeholder:%player_level%>=10  PlaceholderAPI 条件
 * </pre>
 */
public final class ConditionChecker {

    private ConditionChecker() {
    }

    /** 判断玩家是否满足全部条件 */
    public static boolean check(List<String> conditions, Player player) {
        if (conditions == null || conditions.isEmpty()) {
            return true;
        }
        for (String condition : conditions) {
            if (condition == null || condition.trim().isEmpty()) {
                continue;
            }
            if (!checkOne(condition.trim(), player)) {
                return false;
            }
        }
        return true;
    }

    /** 返回第一个不满足的条件，全部满足返回 null（用于提示玩家） */
    public static String firstFailure(List<String> conditions, Player player) {
        if (conditions == null) {
            return null;
        }
        for (String condition : conditions) {
            if (condition == null || condition.trim().isEmpty()) {
                continue;
            }
            if (!checkOne(condition.trim(), player)) {
                return condition.trim();
            }
        }
        return null;
    }

    private static final java.util.Set<String> KNOWN_TYPES =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "permission", "world", "y", "time", "weather", "gamemode",
                    "biome", "money", "placeholder"));

    private static boolean checkOne(String raw, Player player) {
        if (player == null) {
            // 没有玩家上下文（例如控制台发奖）时不能读取世界/权限/余额；
            // 失败关闭，避免条件表被无上下文入口绕过，也避免空指针打断事件处理。
            return false;
        }
        String condition = raw;
        boolean negate = false;
        if (condition.startsWith("!")) {
            negate = true;
            condition = condition.substring(1).trim();
        }
        // 未知/拼错的条件必须失败关闭；否则一个 permission 拼写错误就会变成“所有人可用”。
        int colon = condition.indexOf(':');
        if (colon <= 0 || !KNOWN_TYPES.contains(condition.substring(0, colon).toLowerCase(Locale.ROOT))) {
            return false;
        }
        Boolean result = evaluate(condition, player);
        if (result == null) {
            // 条件写法非法时无论是否带 ! 都必须失败关闭；否则 !gamemode:拼错
            // 会因为“false 取反”变成 true，直接把限制变成无条件放行。
            return false;
        }
        return negate != result.booleanValue();
    }

    /** 返回 null 表示条件写法非法；调用方必须按失败关闭处理。 */
    private static Boolean evaluate(String condition, Player player) {
        int colon = condition.indexOf(':');
        if (colon <= 0) {
            return false;
        }
        String type = condition.substring(0, colon).toLowerCase(Locale.ROOT);
        String value = condition.substring(colon + 1).trim();

        if (type.equals("permission")) {
            return value.isEmpty() ? null : Boolean.valueOf(player.hasPermission(value));
        }
        if (type.equals("world")) {
            return value.isEmpty() ? null : Boolean.valueOf(player.getWorld().getName().equalsIgnoreCase(value));
        }
        if (type.equals("y")) {
            return checkNumber(player.getLocation().getY(), value);
        }
        if (type.equals("time")) {
            long time = player.getWorld().getTime();
            boolean day = time >= 0 && time < 12300;
            if (value.equalsIgnoreCase("day")) {
                return day;
            }
            if (value.equalsIgnoreCase("night")) {
                return !day;
            }
            return null;
        }
        if (type.equals("weather")) {
            World world = player.getWorld();
            if (value.equalsIgnoreCase("clear") || value.equalsIgnoreCase("sun")) {
                return Boolean.valueOf(!world.hasStorm());
            }
            if (value.equalsIgnoreCase("rain") || value.equalsIgnoreCase("storm")) {
                return Boolean.valueOf(world.hasStorm());
            }
            if (value.equalsIgnoreCase("thunder")) {
                return Boolean.valueOf(world.isThundering());
            }
            return null;
        }
        if (type.equals("gamemode")) {
            try {
                GameMode mode = GameMode.valueOf(value.toUpperCase(Locale.ROOT));
                return Boolean.valueOf(player.getGameMode() == mode);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:145", t);
                return null;
            }
        }
        if (type.equals("biome")) {
            String biome = "UNKNOWN";
            try {
                biome = player.getLocation().getBlock().getBiome().name();
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:153", t);
                // 1.15+ 部分版本可能抛异常
            }
            if (value.isEmpty()) {
                return null;
            }
            for (String part : value.split(",")) {
                if (part.trim().equalsIgnoreCase(biome)) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
        if (type.equals("money")) {
            // 配置了余额条件但经济插件不可用时必须失败关闭，不能让条件表变成免费表。
            if (!VaultHook.isEnabled()) {
                return null;
            }
            double balance;
            try {
                balance = VaultHook.getBalance(player);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:174", t);
                return null;
            }
            return checkNumber(balance, value);
        }
        if (type.equals("placeholder")) {
            return checkPlaceholder(value, player);
        }
        // 未知条件失败关闭，避免拼写错误把限制条件变成无条件放行。
        return null;
    }

    /** 解析 >=100 / <=50 / >10 / <5 / 10-20 / 100 这类数值条件；null 表示写法非法。 */
    static Boolean checkNumber(double actual, String expression) {
        String text = expression.trim();
        try {
            if (text.startsWith(">=")) {
                return Boolean.valueOf(actual >= Double.parseDouble(text.substring(2).trim()));
            }
            if (text.startsWith("<=")) {
                return Boolean.valueOf(actual <= Double.parseDouble(text.substring(2).trim()));
            }
            if (text.startsWith(">")) {
                return Boolean.valueOf(actual > Double.parseDouble(text.substring(1).trim()));
            }
            if (text.startsWith("<")) {
                return Boolean.valueOf(actual < Double.parseDouble(text.substring(1).trim()));
            }
            // 先尝试单个数字，负数（例如 y:-5）不能被当成 10-20 这样的区间。
            try {
                return Boolean.valueOf(actual == Double.parseDouble(text));
            } catch (NumberFormatException notSingle) {
                int separator = rangeSeparator(text);
                if (separator < 1 || separator + 1 >= text.length()) {
                    return null;
                }
                double min = Double.parseDouble(text.substring(0, separator).trim());
                double max = Double.parseDouble(text.substring(separator + 1).trim());
                return Boolean.valueOf(actual >= min && actual <= max);
            }
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:214", t);
            return null;
        }
    }

    /**
     * 找到区间表达式的分隔符，跳过开头的正负号和科学计数法里的符号。
     * 这样 y:-5--1 也能解析为 [-5,-1]，不会把两个负号误判成非法写法。
     */
    private static int rangeSeparator(String text) {
        int start = (text.startsWith("-") || text.startsWith("+")) ? 1 : 0;
        for (int i = start; i < text.length(); i++) {
            if (text.charAt(i) != '-') {
                continue;
            }
            if (i > start && text.charAt(i - 1) != 'e' && text.charAt(i - 1) != 'E') {
                return i;
            }
        }
        return -1;
    }

    /** PlaceholderAPI 条件，格式：%变量%>=10；null 表示未安装/解析失败/写法非法。 */
    private static Boolean checkPlaceholder(String expression, Player player) {
        try {
            // PlaceholderAPI 未安装时 apply() 会原样返回表达式，不能拿未解析的
            // "%变量%" 去做字符串大小比较，否则条件可能意外放行。
            if (!PlaceholderHook.isEnabled()) {
                return null;
            }
            String resolved = PlaceholderResolver.resolve(player, expression);
            if (resolved == null || resolved.indexOf('%') >= 0) {
                return null;
            }
            int operatorIndex = -1;
            String operator = null;
            String[] operators = {">=", "<=", "!=", "==", ">", "<", "="};
            for (String candidate : operators) {
                int index = resolved.indexOf(candidate);
                if (index > 0) {
                    operatorIndex = index;
                    operator = candidate;
                    break;
                }
            }
            if (operatorIndex < 0) {
                return Boolean.valueOf(!resolved.trim().isEmpty() && !resolved.equalsIgnoreCase("false")
                        && !resolved.equalsIgnoreCase("no"));
            }
            String left = resolved.substring(0, operatorIndex).trim();
            String right = resolved.substring(operatorIndex + operator.length()).trim();
            double leftNumber;
            double rightNumber;
            try {
                leftNumber = Double.parseDouble(left);
                rightNumber = Double.parseDouble(right);
            } catch (Throwable t) {
                com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:270", t);
                if (operator.equals("==") || operator.equals("=")) {
                    return Boolean.valueOf(left.equalsIgnoreCase(right));
                }
                if (operator.equals("!=")) {
                    return Boolean.valueOf(!left.equalsIgnoreCase(right));
                }
                // 字符串无法可靠比较大小，必须失败关闭而不是按字典序猜测。
                return null;
            }
            if (operator.equals(">=")) {
                return Boolean.valueOf(leftNumber >= rightNumber);
            }
            if (operator.equals("<=")) {
                return Boolean.valueOf(leftNumber <= rightNumber);
            }
            if (operator.equals(">")) {
                return Boolean.valueOf(leftNumber > rightNumber);
            }
            if (operator.equals("<")) {
                return Boolean.valueOf(leftNumber < rightNumber);
            }
            if (operator.equals("!=")) {
                return Boolean.valueOf(leftNumber != rightNumber);
            }
            return Boolean.valueOf(leftNumber == rightNumber);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/loot/ConditionChecker.java:296", t);
            return null;
        }
    }

    /** 内部使用的 PlaceholderAPI 解析器 */
    private static final class PlaceholderResolver {

        static String resolve(Player player, String text) {
            // 复用 PlaceholderHook 的实时状态，PAPI 后加载/reload 也能生效，
            // 不会因为本类先初始化而永久缓存 null 反射方法。
            return PlaceholderHook.apply(player, text);
        }
    }

    /** 把条件列表转成可读文本 */
    public static String describe(List<String> conditions) {
        if (conditions == null || conditions.isEmpty()) {
            return "无";
        }
        StringBuilder builder = new StringBuilder();
        for (String condition : conditions) {
            if (builder.length() > 0) {
                builder.append(", ");
            }
            builder.append(condition);
        }
        // 避免过长
        String text = builder.toString();
        if (text.length() > 60) {
            text = text.substring(0, 57) + "...";
        }
        return Text.strip(text);
    }
}
