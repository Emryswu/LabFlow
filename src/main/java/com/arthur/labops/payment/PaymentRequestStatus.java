package com.arthur.labops.payment;

public enum PaymentRequestStatus {
    /** 本地已接受，渠道还没确认。 */
    PENDING,
    /** 渠道已接受。真正结清资金的是回调，这里只表示已经发出。 */
    SENT,
    /** 上一次尝试失败，仍可以重试。 */
    FAILED,
    /** 重试超过上限，已生成差错工单交给人工处理。 */
    ABANDONED,
    /**
     * 这个意图已经不再适用，绝不能发送。未付款就关闭的订单什么都不欠，忽略这一点
     * 去重试，就会为平台已经让出去的预约扣款。
     */
    OBSOLETE
}
