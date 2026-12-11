package com.arthur.labops.payment;

import java.time.Instant;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

/**
 * 字段长度故意和流水表的列宽保持一致。如果不限制，超长的值会一路写到数据库，
 * 再以约束冲突的形式返回，看起来和重复 key 冲突一模一样。这种含糊会让一笔
 * 真实的支付被悄悄当成“已经记过了”。
 */
public record PaymentCallbackRequest(
        @NotBlank @Size(max = 64) String orderNo,
        @NotBlank @Size(max = 120) String idempotencyKey,
        @NotNull PaymentTransactionType type,
        @NotNull @Positive Long amountCents,
        @NotBlank @Size(max = 80) String channelTxnId,
        @NotBlank @Size(max = 30) String status,
        @NotNull Instant occurredAt) {

    /** 渠道结果里唯一表示钱真的转了的那一种。 */
    public static final String STATUS_SUCCESS = "SUCCESS";

    public boolean succeeded() {
        return STATUS_SUCCESS.equalsIgnoreCase(status);
    }
}
