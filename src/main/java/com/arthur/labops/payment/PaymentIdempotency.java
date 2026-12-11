package com.arthur.labops.payment;

/**
 * 出站请求的稳定幂等 key。
 *
 * <p>一个 key 代表一个<em>意图</em>，对一个订单来说它最多只该发生一次，所以这个
 * 意图的每次重试都复用同一个 key，渠道会把这些尝试合并成一笔交易。不同原因用
 * 不同的 key，因为一个订单在生命周期里确实可能欠两笔不同的退款：取消退款和
 * 付款窗口关闭后才到账的钱的退款不是同一个意图，不能互相去重。
 */
public final class PaymentIdempotency {

    private PaymentIdempotency() {
    }

    /** 订单唯一的那一笔全额付款。 */
    public static String payment(String orderNo) {
        return orderNo + ":PAY";
    }

    /** 已取消预约的退款。 */
    public static String cancellationRefund(String orderNo) {
        return orderNo + ":REF:CANCEL";
    }

    /** 退回付款窗口已经关闭订单之后才到账的钱。 */
    public static String latePaymentRefund(String orderNo) {
        return orderNo + ":REF:LATE";
    }
}
