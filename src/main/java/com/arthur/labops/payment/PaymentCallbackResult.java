package com.arthur.labops.payment;

/**
 * @param accepted 回调是已记录回调的重放时为 false
 */
public record PaymentCallbackResult(String orderNo, boolean accepted, PaymentOrderStatus orderStatus) {
}
