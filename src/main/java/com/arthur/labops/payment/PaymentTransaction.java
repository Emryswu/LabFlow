package com.arthur.labops.payment;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 本地支付流水。每个被接受的渠道回调恰好对应一行。
 *
 * <p>{@code idempotency_key} 上有唯一索引，所以重放的回调会在数据库插入时落败，
 * 而不是靠应用层“我见过这个吗”的检查。先读后写的检查仍会让同一个回调的两次
 * 并发投递都通过。
 */
@Entity
@Table(name = "payment_transactions")
public class PaymentTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_no", nullable = false, length = 64)
    private String orderNo;

    @Column(name = "idempotency_key", nullable = false, length = 120)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentTransactionType type;

    @Column(name = "amount_cents", nullable = false)
    private long amountCents;

    @Column(name = "channel_txn_id", nullable = false, length = 80)
    private String channelTxnId;

    @Column(name = "channel_status", nullable = false, length = 30)
    private String channelStatus;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PaymentTransaction() {
    }

    public PaymentTransaction(String orderNo, String idempotencyKey, PaymentTransactionType type,
                              long amountCents, String channelTxnId, String channelStatus, Instant occurredAt) {
        this.orderNo = orderNo;
        this.idempotencyKey = idempotencyKey;
        this.type = type;
        this.amountCents = amountCents;
        this.channelTxnId = channelTxnId;
        this.channelStatus = channelStatus;
        this.occurredAt = occurredAt;
        this.createdAt = Instant.now();
    }

    public Long getId() { return id; }
    public String getOrderNo() { return orderNo; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public PaymentTransactionType getType() { return type; }
    public long getAmountCents() { return amountCents; }
    public String getChannelTxnId() { return channelTxnId; }
    public String getChannelStatus() { return channelStatus; }
    public Instant getOccurredAt() { return occurredAt; }
    public Instant getCreatedAt() { return createdAt; }

    /** 对订单净额的带符号贡献。 */
    public long signedCents() {
        return type == PaymentTransactionType.REFUND ? -amountCents : amountCents;
    }
}
