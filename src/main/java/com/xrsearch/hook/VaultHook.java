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

    /** 取余额（兼容语义：不可用/异常时返回 0）。 */
    public static double getBalance(Player player) {
        double value = balanceOrNaN(player);
        return Double.isNaN(value) ? 0.0D : value;
    }

    /**
     * P0-02 operationId 经济账本：读取精确余额快照，不可用/异常返回 NaN 而不是 0，
     * 避免把查询失败误判为“余额为 0”而影响恢复阶段的经济状态判定。
     */
    public static double balanceOrNaN(Player player) {
        if (!isEnabled() || player == null) {
            return Double.NaN;
        }
        return invokeBalance(player);
    }

    /** 崩溃恢复线程按 UUID 读取离线玩家余额快照；无法确认时返回 NaN。 */
    public static double balanceOrNaN(UUID playerId) {
        if (!isEnabled() || playerId == null) {
            return Double.NaN;
        }
        try {
            OfflinePlayer offline = Bukkit.getOfflinePlayer(playerId);
            if (offline == null) {
                return Double.NaN;
            }
            return invokeBalance(offline);
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:balanceOrNaN-offline", t);
            return Double.NaN;
        }
    }

    private static double invokeBalance(OfflinePlayer target) {
        try {
            Object value = getBalance.invoke(economy, target);
            return value instanceof Number ? ((Number) value).doubleValue() : Double.NaN;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:83", t);
            return Double.NaN;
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

    /**
     * P1-01 可选的经济 provider 回执校验器。
     * <p>
     * Vault 标准接口只返回 {@code EconomyResponse}，没有幂等交易号，进程在
     * “已扣费但未写 PAID”窗口崩溃后无法从 Vault 侧回查。支持交易号/幂等回执的
     * 经济实现（或附属插件）可以通过本接口给出明确结论，从而让恢复线程区分
     * “已扣费”和“未扣费”；没有安装时返回 {@code null}，恢复线程一律进入人工对账队列。
     */
    public interface DebitVerifier {
        /**
         * @param operationId XrSearch 领奖 operationId（同一次领取全局唯一）
         * @return {@link Boolean#TRUE} 已扣费 / {@link Boolean#FALSE} 未扣费 / {@code null} 无法确认
         */
        Boolean debited(String operationId);
    }

    private static volatile DebitVerifier debitVerifier;
    private static volatile RefundVerifier refundVerifier;

    /**
     * P0-01 可选的经济 provider 退款回执校验器。
     * <p>
     * 与 {@link DebitVerifier} 对称：支持幂等/交易号的 provider 可以在 REFUNDING 记录恢复时
     * 明确回答“这笔退款是否已经到账”。回答 TRUE 表示允许直接补写 REFUNDED 终态而不再次加款；
     * 回答 FALSE 表示明确未退款，才允许重试一次 deposit；返回 null 时退回余额快照比对或保持未决。
     */
    public interface RefundVerifier {
        /**
         * @param operationId XrSearch 领奖 operationId（同一次领取全局唯一）
         * @return {@link Boolean#TRUE} 已退款 / {@link Boolean#FALSE} 未退款 / {@code null} 无法确认
         */
        Boolean refunded(String operationId);
    }

    /** 安装/清除 provider 回执校验器（传 null 表示仅使用 Vault 标准接口）。 */
    public static void setDebitVerifier(DebitVerifier verifier) {
        debitVerifier = verifier;
    }

    /** 安装/清除退款回执校验器（P0-01，传 null 表示仅使用余额快照核对）。 */
    public static void setRefundVerifier(RefundVerifier verifier) {
        refundVerifier = verifier;
    }

    /**
     * 查询 provider 侧是否已退款。没有校验器、或校验器无法回答时返回 {@code null}，
     * 调用方必须按“未知”处理并退回余额快照对比，仍无法确认时保持 REFUNDING 未决。
     */
    public static Boolean verifyRefunded(String operationId) {
        RefundVerifier verifier = refundVerifier;
        if (verifier == null || operationId == null) {
            return null;
        }
        try {
            return verifier.refunded(operationId);
        } catch (Throwable failure) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:refundVerifier", failure);
            return null;
        }
    }

    /**
     * 查询 provider 侧是否已扣费。没有校验器、或校验器无法回答时返回 {@code null}，
     * 调用方必须按“未知”处理，不得据此自动退款。
     */
    public static Boolean verifyDebited(String operationId) {
        DebitVerifier verifier = debitVerifier;
        if (verifier == null || operationId == null) {
            return null;
        }
        try {
            return verifier.debited(operationId);
        } catch (Throwable failure) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:debitVerifier", failure);
            return null;
        }
    }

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

    /** P0-01 退款结果：明确失败（未入账） */
    public static final int DEPOSIT_FAILED = 0;
    /** P0-01 退款结果：EconomyResponse.transactionSuccess() == true */
    public static final int DEPOSIT_SUCCESS = 1;
    /** P0-01 退款结果：调用抛异常，无法确认银行侧是否已入账，必须按 REFUNDING 证据（回执/余额）核对 */
    public static final int DEPOSIT_UNKNOWN = -1;

    /**
     * P0-03 崩溃恢复：玩家不在线时按 UUID 退还已扣费用（通过 OfflinePlayer 调用 Vault）。
     * 兼容签名：仅明确成功返回 true。
     */
    public static boolean deposit(UUID playerId, double amount) {
        return depositStatus(playerId, amount) == DEPOSIT_SUCCESS;
    }

    /**
     * P0-01 退款状态版：区分“明确失败”“明确成功”与“调用异常结果未知”。
     * 后者绝不能被上层当作未退款而盲目重试；r8 起默认 fail-closed：无 provider 按 operationId
     * 可验证回执时保持持久化 REFUNDING 未决，不凭共享余额猜测加款或写终态，等待可信回执或人工核对。
     */
    public static int depositStatus(UUID playerId, double amount) {
        if (!isEnabled() || playerId == null || amount <= 0.0D) {
            return DEPOSIT_FAILED;
        }
        try {
            OfflinePlayer offline = Bukkit.getOfflinePlayer(playerId);
            if (offline == null) {
                return DEPOSIT_FAILED;
            }
            Object response = deposit.invoke(economy, offline, amount);
            return response != null && (Boolean) success.invoke(response)
                    ? DEPOSIT_SUCCESS : DEPOSIT_FAILED;
        } catch (Throwable t) {
            com.xrsearch.util.ExceptionLog.warn("com/xrsearch/hook/VaultHook.java:depositStatus", t);
            return DEPOSIT_UNKNOWN;
        }
    }

}
