package com.xrsearch.hook;

import com.xrsearch.XrSearch;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

import java.lang.reflect.Method;
import java.util.UUID;

/**
 * Vault 经济挂钩。
 * <p>
 * 使用反射调用，因此即使服务器没有安装 Vault 也能正常启动，
 * 只是与金钱相关的功能会自动跳过。
 */
public final class VaultHook {

    private static volatile Object economy;
    private static volatile Method getBalance;
    private static volatile Method has;
    private static volatile Method withdraw;
    private static volatile Method deposit;
    private static volatile Method success;

    private VaultHook() {
    }

    /** 插件启动时调用；所有字段在完整构建后一次性发布，避免重载时读到半初始化状态 */
    public static void init() {
        economy = null;
        getBalance = null;
        has = null;
        withdraw = null;
        deposit = null;
        success = null;
        XrSearch plugin = XrSearch.getInstance();
        if (plugin != null && plugin.getSettings() != null && !plugin.getSettings().economyEnabled) {
            return;
        }
        try {
            Class<?> economyClass = Class.forName("net.milkbowl.vault.economy.Economy");
            Object registration = Bukkit.getServicesManager().getRegistration(economyClass);
            if (registration == null) {
                return;
            }
            Method getProvider = registration.getClass().getMethod("getProvider");
            Object newEconomy = getProvider.invoke(registration);
            if (newEconomy == null) {
                return;
            }
            Method newGetBalance = economyClass.getMethod("getBalance", OfflinePlayer.class);
            Method newHas = economyClass.getMethod("has", OfflinePlayer.class, double.class);
            Method newWithdraw = economyClass.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
            Method newDeposit = economyClass.getMethod("depositPlayer", OfflinePlayer.class, double.class);
            Class<?> responseClass = Class.forName("net.milkbowl.vault.economy.EconomyResponse");
            Method newSuccess = responseClass.getMethod("transactionSuccess");
            // 最后再发布 economy；前面的 volatile 写保证方法句柄对读者可见。
            getBalance = newGetBalance;
            has = newHas;
            withdraw = newWithdraw;
            deposit = newDeposit;
            success = newSuccess;
            economy = newEconomy;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:65", t);
            economy = null;
        }
    }

    /** 是否可用 */
    public static boolean isEnabled() {
        return economy != null;
    }

    /** 取余额 */
    public static double getBalance(Player player) {
        if (!isEnabled() || player == null) {
            return 0.0D;
        }
        try {
            Object value = getBalance.invoke(economy, player);
            return value instanceof Number ? ((Number) value).doubleValue() : 0.0D;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:83", t);
            return 0.0D;
        }
    }

    /** 是否拥有足够金钱 */
    public static boolean has(Player player, double amount) {
        if (!isEnabled() || player == null) {
            return false;
        }
        try {
            Object value = has.invoke(economy, player, amount);
            return value instanceof Boolean && (Boolean) value;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:96", t);
            return false;
        }
    }

    /** 扣费结果：明确失败（未扣款） */
    public static final int WITHDRAW_FAILED = 0;
    /** 扣费结果：EconomyResponse.transactionSuccess() == true */
    public static final int WITHDRAW_SUCCESS = 1;
    /** 扣费结果：调用抛异常，无法确认银行侧是否已扣款，必须保留未决 WAL 走恢复 */
    public static final int WITHDRAW_UNKNOWN = -1;

    /** 扣钱（兼容签名：仅 transactionSuccess==true 返回 true）。 */
    public static boolean withdraw(Player player, double amount) {
        return withdrawStatus(player, amount) == WITHDRAW_SUCCESS;
    }

    /**
     * P0-02：区分“明确未扣款”与“调用异常无法确认经济状态”。
     * 后者绝不能被上层当作未扣费直接回滚，必须保留 WITHDRAWING/PAID 未决记录等恢复确认。
     */
    public static int withdrawStatus(Player player, double amount) {
        if (!isEnabled() || player == null) {
            return WITHDRAW_FAILED;
        }
        try {
            Object response = withdraw.invoke(economy, player, amount);
            return response != null && (Boolean) success.invoke(response)
                    ? WITHDRAW_SUCCESS : WITHDRAW_FAILED;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:109", t);
            return WITHDRAW_UNKNOWN;
        }
    }

    /** 加钱 */
    public static boolean deposit(Player player, double amount) {
        if (!isEnabled() || player == null) {
            return false;
        }
        try {
            Object response = deposit.invoke(economy, player, amount);
            return response != null && (Boolean) success.invoke(response);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:122", t);
            return false;
        }
    }

    /** P0-03 崩溃恢复：玩家不在线时按 UUID 退还已扣费用（通过 OfflinePlayer 调用 Vault）。 */
    public static boolean deposit(UUID playerId, double amount) {
        if (!isEnabled() || playerId == null || amount <= 0.0D) {
            return false;
        }
        try {
            OfflinePlayer offline = Bukkit.getOfflinePlayer(playerId);
            if (offline == null) {
                return false;
            }
            Object response = deposit.invoke(economy, offline, amount);
            return response != null && (Boolean) success.invoke(response);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:139", t);
            return false;
        }
    }

}
