package com.xrsearch.search;

/**
 * P0-01 r9：人工对账公共入口的三态结果，供命令层与第三方调用方区分
 * “结算成功 / 未发起已拒绝 / 已发起但结果未知需核对”，避免把未决失败误导为可盲目重跑。
 */
public enum ManualReconciliationResult {
    /** 经济动作与终态已完成（REFUNDED 已落盘，或重试成功结算）。 */
    SETTLED,
    /** 未发起任何经济动作即被拒绝（状态不符、人工重试已消费、线程不符、转换未落盘等）。 */
    REJECTED,
    /** 已发起 Vault 动作但结果未确认（失败/异常/终态写失败），记录保持持久化未决，需按状态核对。 */
    UNKNOWN
}
