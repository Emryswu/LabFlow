package com.arthur.labops.payment;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * 平台向渠道发起的一次请求，以及它的投递状态。
 *
 * <p>{@code idempotencyKey} 代表<em>意图</em>而不是某次尝试，比如“订单 X 的全额付款”
 * “订单 X 的取消退款”。每次尝试用 {@link #channelKey()}，它只在渠道给出明确拒绝后
 * 才变化。传输失败时保留同一个渠道 key，因为结果未知，换新 key 可能把不确定变成
 * 重复付款。
 */
@Entity
@Table(name = "payment_requests")
public class PaymentRequest {

    /** 尝试次数上限，超过后交给人工处理。 */
    static final int MAX_ATTEMPTS = 8;
    static final int MAX_ERROR_LENGTH = 500;
    private static final int MAX_BACKOFF_SHIFT = 20;

    private static final Duration BASE_BACKOFF = Duration.ofSeconds(5);
    private static final Duration MAX_BACKOFF = Duration.ofMinutes(10);

    enum Applicability {
        OWED,
        SPENT,
        DRIFTED
    }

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

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PaymentRequestStatus status;

    @Column(nullable = false)
    private int attempts;

    /**
     * 渠道对这个意图给出最终拒绝的次数。只有这个计数会改变出示给渠道的 key；本地
     * 发送失败不改它，因为我们不知道渠道是否收到了那次尝试，必须用同一个 key 再问。
     */
    @Column(name = "channel_attempt", nullable = false)
    private int channelAttempt;

    @Column(name = "last_error", length = MAX_ERROR_LENGTH)
    private String lastError;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PaymentRequest() {
    }

    public PaymentRequest(String orderNo, String idempotencyKey, PaymentTransactionType type, long amountCents) {
        if (orderNo == null || orderNo.isBlank()) {
            throw new IllegalArgumentException("orderNo must not be blank");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        Objects.requireNonNull(type, "type must not be null");
        if (amountCents <= 0) {
            throw new IllegalArgumentException("amountCents must be positive");
        }
        this.orderNo = orderNo;
        this.idempotencyKey = idempotencyKey;
        this.type = type;
        this.amountCents = amountCents;
        this.status = PaymentRequestStatus.PENDING;
        this.nextAttemptAt = Instant.now();
        this.createdAt = this.nextAttemptAt;
        this.updatedAt = this.createdAt;
    }

    public Long getId() { return id; }
    public String getOrderNo() { return orderNo; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public PaymentTransactionType getType() { return type; }
    public long getAmountCents() { return amountCents; }
    public PaymentRequestStatus getStatus() { return status; }
    public int getAttempts() { return attempts; }
    public int getChannelAttempt() { return channelAttempt; }

    public String channelKey() {
        return channelAttempt == 0 ? idempotencyKey : idempotencyKey + "#" + channelAttempt;
    }

    public boolean matchesChannelKey(String expectedChannelKey) {
        return expectedChannelKey != null && channelKey().equals(expectedChannelKey);
    }

    public String getLastError() { return lastError; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }

    Applicability applicabilityTo(PaymentOrder order) {
        if (order == null) {
            return Applicability.SPENT;
        }
        if (type == PaymentTransactionType.REFUND) {
            long refundable = order.refundableCents();
            if (refundable <= 0) {
                return Applicability.SPENT;
            }
            return amountCents <= refundable ? Applicability.OWED : Applicability.DRIFTED;
        }
        if (order.getStatus() != PaymentOrderStatus.AWAITING_PAYMENT) {
            return Applicability.SPENT;
        }
        return order.acceptsPayment(amountCents) ? Applicability.OWED : Applicability.DRIFTED;
    }

    /** 不管什么原因，这条请求都不会再发送了。 */
    public boolean isSettled() {
        return status == PaymentRequestStatus.SENT
                || status == PaymentRequestStatus.ABANDONED
                || status == PaymentRequestStatus.OBSOLETE;
    }

    public boolean markObsolete() {
        if (isSettled()) {
            return false;
        }
        this.status = PaymentRequestStatus.OBSOLETE;
        this.updatedAt = Instant.now();
        return true;
    }

    /**
     * 明确的 FAILED 结果属于某一次渠道尝试。它可能在那次尝试被标为 SENT 之后到达，
     * 可能在仍是 PENDING 时同步返回，也可能在传输异常把它置为 FAILED 之后到达。
     * 渠道一旦答复，这三种情况意思相同：那次尝试没有动钱，这个意图仍然欠着，
     * 换一个新的渠道 key 继续。
     *
     * <p>只有 PENDING 还没有把这次实际尝试计入重试预算。SENT 已经被 markSent 计过，
     * FAILED 已经被 markFailed 计过，在这里再计一次会让一次渠道调用烧掉两个重试名额。
     *
     * @return 已排队等待下一次渠道尝试时为 true；意图已终结或重试预算已用尽时为 false
     */
    public boolean reopenAfterChannelRejection(String reason) {
        return reopenAfterChannelRejection(reason, Instant.now());
    }

    boolean reopenAfterChannelRejection(String reason, Instant now) {
        if (status == PaymentRequestStatus.ABANDONED || status == PaymentRequestStatus.OBSOLETE) {
            return false;
        }
        if (status != PaymentRequestStatus.PENDING
                && status != PaymentRequestStatus.FAILED
                && status != PaymentRequestStatus.SENT) {
            return false;
        }
        if (status == PaymentRequestStatus.PENDING) {
            this.attempts += 1;
        }
        this.channelAttempt += 1;
        this.lastError = truncateError(reason);
        this.updatedAt = now;
        if (attempts >= MAX_ATTEMPTS) {
            this.status = PaymentRequestStatus.ABANDONED;
            return false;
        }
        // 新渠道 key 还没尝试。若它也同步被拒绝，旧 key 的发送结果会被丢弃，
        // 因此必须由这次回调把尝试计入预算。
        this.status = PaymentRequestStatus.PENDING;
        this.nextAttemptAt = now;
        return true;
    }

    public void markSent() {
        this.status = PaymentRequestStatus.SENT;
        this.attempts += 1;
        this.lastError = null;
        this.updatedAt = Instant.now();
    }

    /** @return 这次尝试用尽了重试预算时为 true */
    public boolean markFailed(String error) {
        return markFailed(error, Instant.now());
    }

    boolean markFailed(String error, Instant now) {
        this.attempts += 1;
        this.lastError = truncateError(error);
        this.updatedAt = now;
        if (attempts >= MAX_ATTEMPTS) {
            this.status = PaymentRequestStatus.ABANDONED;
            return true;
        }
        this.status = PaymentRequestStatus.FAILED;
        long backoffMillis = Math.min(
                MAX_BACKOFF.toMillis(),
                BASE_BACKOFF.toMillis() * (1L << Math.min(attempts - 1, MAX_BACKOFF_SHIFT)));
        this.nextAttemptAt = now.plusMillis(backoffMillis);
        return false;
    }

    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }
}
