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
import jakarta.persistence.Version;

/**
 * 一个预约的资金在本地的累计账。权威的历史记录是 {@link PaymentTransaction}；
 * 这一行是它汇总后的视图，所以这里的每次修改都由一次被接受的回调驱动，
 * 永远不由客户端请求驱动。
 */
@Entity
@Table(name = "payment_orders")
public class PaymentOrder {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "order_no", nullable = false, unique = true, length = 64)
    private String orderNo;

    @Column(name = "reservation_id", nullable = false, unique = true)
    private Long reservationId;

    @Column(name = "equipment_id", nullable = false)
    private Long equipmentId;

    @Column(name = "payer_id", nullable = false)
    private Long payerId;

    @Column(name = "amount_cents", nullable = false)
    private long amountCents;

    @Column(name = "paid_cents", nullable = false)
    private long paidCents;

    @Column(name = "refunded_cents", nullable = false)
    private long refundedCents;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private PaymentOrderStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Version
    private long version;

    protected PaymentOrder() {
    }

    public PaymentOrder(String orderNo, Long reservationId, Long equipmentId, Long payerId, long amountCents) {
        this.orderNo = orderNo;
        this.reservationId = reservationId;
        this.equipmentId = equipmentId;
        this.payerId = payerId;
        this.amountCents = amountCents;
        this.status = PaymentOrderStatus.AWAITING_PAYMENT;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    public Long getId() { return id; }
    public String getOrderNo() { return orderNo; }
    public Long getReservationId() { return reservationId; }
    public Long getEquipmentId() { return equipmentId; }
    public Long getPayerId() { return payerId; }
    public long getAmountCents() { return amountCents; }
    public long getPaidCents() { return paidCents; }
    public long getRefundedCents() { return refundedCents; }
    public PaymentOrderStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public long getVersion() { return version; }

    /** 渠道对这个订单应当持有的净额。 */
    public long netCents() {
        return paidCents - refundedCents;
    }

    public long refundableCents() {
        return paidCents - refundedCents;
    }

    /** 订单结清前还欠的金额。 */
    public long outstandingCents() {
        return amountCents - paidCents;
    }

    /**
     * 平台一个订单只卖一样东西，也只收一笔钱。部分付款和拆分付款故意不支持，
     * 所以唯一说得通的金额就是还没付的那部分。其他金额都是平台没法归属的钱，
     * 硬要归属的话，一分钱就能把一笔 6000 分的预约结清。
     */
    public boolean acceptsPayment(long cents) {
        return cents == outstandingCents();
    }

    /** 退款永远不能超过渠道还替我们持有的金额。 */
    public boolean acceptsRefund(long cents) {
        return cents > 0 && cents <= refundableCents();
    }

    public void applyPayment(long cents) {
        if (!acceptsPayment(cents)) {
            // 调用方应当先询问过，并且在不做任何入账的情况下回复了渠道。
            // 走到这里是 bug，不是输入有误。
            throw new IllegalArgumentException(
                    "支付金额 " + cents + " 分与订单待付金额 " + outstandingCents() + " 分不符");
        }
        this.paidCents += cents;
        this.status = paidCents >= amountCents ? PaymentOrderStatus.PAID : PaymentOrderStatus.AWAITING_PAYMENT;
        this.updatedAt = Instant.now();
    }

    /**
     * 迟到的回调仍然是“这个订单的扣款”。接受其他金额，就会记下（并自动退回）一个
     * 我们没法归到已释放预约上的数字。未付款就关闭的订单 {@code paidCents == 0}，
     * 所以唯一说得通的数字是最初的应付金额。
     */
    public boolean acceptsLatePayment(long cents) {
        return cents == amountCents && paidCents == 0;
    }

    /**
     * 订单已经关闭之后才到账的钱。它是真实的，必须入账，但订单不会因此结清：
     * 平台替一个已经不存在的预约拿着钱，需要退回去。如果把它当普通付款记上，
     * 就会悄悄出现“预约 EXPIRED、订单 PAID、钱被留下”这种状态。
     */
    public void applyLatePayment(long cents) {
        if (!acceptsLatePayment(cents)) {
            throw new IllegalArgumentException(
                    "迟到支付金额 " + cents + " 分与已关闭订单金额 " + amountCents
                            + " 分不符（已入账 " + paidCents + " 分）");
        }
        this.paidCents += cents;
        this.status = PaymentOrderStatus.REFUND_DUE;
        this.updatedAt = Instant.now();
    }

    public void applyRefund(long cents) {
        if (!acceptsRefund(cents)) {
            throw new IllegalArgumentException(
                    "退款金额 " + cents + " 分超过可退金额 " + refundableCents() + " 分");
        }
        this.refundedCents += cents;
        this.status = this.refundedCents >= this.paidCents
                ? PaymentOrderStatus.REFUNDED
                : PaymentOrderStatus.PARTIALLY_REFUNDED;
        this.updatedAt = Instant.now();
    }

    public void close() {
        this.status = PaymentOrderStatus.CLOSED;
        this.updatedAt = Instant.now();
    }
}
