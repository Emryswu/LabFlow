package com.arthur.labops.payment.reconcile;

public enum DiscrepancyType {
    /** 渠道结算了一笔本地流水里没有记录的钱。 */
    MISSING_LOCALLY,
    /** 本地流水记了一笔渠道账单上没有的钱。 */
    MISSING_IN_CHANNEL,
    /** 双方都知道这个订单，但净额不一致。 */
    AMOUNT_MISMATCH,
    /** 金额一致，但订单的本地状态和渠道结算的结果矛盾。 */
    STATUS_MISMATCH
}
