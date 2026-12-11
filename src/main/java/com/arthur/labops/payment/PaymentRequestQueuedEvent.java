package com.arthur.labops.payment;

/**
 * 在产生这笔请求的事务内发布，提交后才处理。绝不能为一个随后回滚了的取消
 * 把退款发出去。
 */
public record PaymentRequestQueuedEvent(String idempotencyKey) {
}
