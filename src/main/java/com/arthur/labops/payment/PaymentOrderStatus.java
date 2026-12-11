package com.arthur.labops.payment;

public enum PaymentOrderStatus {
    /** 订单已开出，等渠道报告付款成功。 */
    AWAITING_PAYMENT,
    PAID,
    /**
     * 预约已经关闭，却收到了钱，也就是付款窗口过后才到账的付款。平台持有这笔钱并
     * 需要退回，这不是一个已结清的订单。
     */
    REFUND_DUE,
    PARTIALLY_REFUNDED,
    REFUNDED,
    /** 未付款即关闭（付款窗口已过）。 */
    CLOSED
}
