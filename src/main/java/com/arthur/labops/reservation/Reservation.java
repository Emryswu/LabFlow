package com.arthur.labops.reservation;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import com.arthur.labops.equipment.Equipment;

@Entity
@Table(name = "equipment_reservations")
public class Reservation {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "equipment_id", nullable = false)
    private Equipment equipment;

    @Column(name = "requester_id", nullable = false)
    private Long requesterId;

    @Column(name = "requester_name", nullable = false, length = 80)
    private String requesterName;

    @Column(nullable = false, length = 500)
    private String purpose;

    @Column(name = "start_time", nullable = false)
    private Instant startTime;

    @Column(name = "end_time", nullable = false)
    private Instant endTime;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ReservationStatus status;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    /**
     * 短付款窗口的截止时间。只在预约处于 AWAITING_PAYMENT 时设置；付款这件事无论
     * 结果如何一旦有定论就清空。
     */
    @Column(name = "payment_deadline")
    private Instant paymentDeadline;

    /**
     * 第二道防线，检测丢失更新。状态变更时的 PESSIMISTIC_WRITE 仍是主要的正确性保证；
     * {@code @Version} 让并发写入方在任何数据库上都会失败，包括 {@code FOR UPDATE}
     * 不会串行化的 H2。
     */
    @Version
    private long version;

    protected Reservation() {
    }

    public Reservation(Equipment equipment, Long requesterId, String requesterName,
                       String purpose, Instant startTime, Instant endTime, Instant expiresAt) {
        this.equipment = equipment;
        this.requesterId = requesterId;
        this.requesterName = requesterName;
        this.purpose = purpose;
        this.startTime = startTime;
        this.endTime = endTime;
        this.status = ReservationStatus.PENDING;
        this.createdAt = Instant.now();
        this.expiresAt = expiresAt.isBefore(endTime) ? expiresAt : endTime;
    }

    public Long getId() { return id; }
    public Equipment getEquipment() { return equipment; }
    public Long getRequesterId() { return requesterId; }
    public String getRequesterName() { return requesterName; }
    public String getPurpose() { return purpose; }
    public Instant getStartTime() { return startTime; }
    public Instant getEndTime() { return endTime; }
    public ReservationStatus getStatus() { return status; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getPaymentDeadline() { return paymentDeadline; }
    public long getVersion() { return version; }

    /**
     * 与 {@code [start, end)} 的半开区间重叠判断：首尾相接的时段不算冲突。规则和
     * {@link ReservationRepository#findConflictsForUpdate} 一样，审批时真正执行的就是那个。
     */
    public boolean overlaps(Instant start, Instant end) {
        return startTime.isBefore(end) && endTime.isAfter(start);
    }

    public void approve() {
        status = ReservationStatus.APPROVED;
    }

    /** 已批准，但设备收费：时段保留到 {@code deadline}。 */
    public void awaitPayment(Instant deadline) {
        status = ReservationStatus.AWAITING_PAYMENT;
        paymentDeadline = deadline;
    }

    public void markPaid() {
        status = ReservationStatus.PAID;
        paymentDeadline = null;
    }

    /**
     * 付款后取消。时段立即释放（退款在途不是继续占着设备的理由），但预约保持打开，
     * 直到退款回调确认。
     */
    public void beginRefund() {
        status = ReservationStatus.REFUNDING;
        paymentDeadline = null;
    }

    /**
     * 关闭一个主动取消、且订单已全额退款的预约。
     */
    public void completeRefund() {
        status = ReservationStatus.CANCELLED;
    }

    /**
     * 全额退款回调：释放尚未开始的 PAID 时段，或者随时关闭 REFUNDING。调用方持有行锁，
     * 并确认订单已全额退款；{@code now} 是回调处理时间，不是渠道时间戳。
     */
    public boolean cancelOnFullRefundIfNotStarted(Instant now) {
        if (status == ReservationStatus.REFUNDING
                || (status == ReservationStatus.PAID && now.isBefore(startTime))) {
            status = ReservationStatus.CANCELLED;
            return true;
        }
        return false;
    }

    /**
     * 关闭付款窗口已过、仍未付款的预约，并归还时段。做法和 {@link #expireIfPending(Instant)}
     * 一样：调用方持有行锁，这里再检查一次状态，这样迟到的定时器不会撤销已经先到的付款。
     */
    public boolean closeIfPaymentWindowElapsed(Instant now) {
        if (status == ReservationStatus.AWAITING_PAYMENT
                && paymentDeadline != null && !paymentDeadline.isAfter(now)) {
            status = ReservationStatus.EXPIRED;
            paymentDeadline = null;
            return true;
        }
        return false;
    }

    public void reject() {
        status = ReservationStatus.REJECTED;
    }

    public void cancel() {
        status = ReservationStatus.CANCELLED;
    }

    public void complete() {
        status = ReservationStatus.COMPLETED;
    }

    /**
     * 关闭时段已结束的已确认预约。没有这一步，没人点“完成”的 APPROVED 或 PAID 预约会
     * 永远留在占用集合和配额集合里：一直占申请人的配额，每次冲突检查和设备状态扫描
     * 都还会读到它。做法和 {@link #expireIfPending(Instant)} 一样：调用方持有行锁，
     * 这里再检查一次状态，这样迟到的扫描不会撤销取消或退款。
     */
    public boolean completeIfEnded(Instant now) {
        if (isConfirmedAndEnded(now)) {
            status = ReservationStatus.COMPLETED;
            return true;
        }
        return false;
    }

    /**
     * 结束时间已过的已确认时段。它已经被用过了，所以不能再取消或退款，由补偿扫描把它
     * 完成。取消和完成都会问这个方法，所以扫描有没有跑过，永远不会改变取消得到的答复。
     */
    public boolean isConfirmedAndEnded(Instant now) {
        return ReservationStatuses.CONFIRMED.contains(status) && !endTime.isAfter(now);
    }

    public boolean expireIfPending(Instant now) {
        if (status == ReservationStatus.PENDING
                && (!expiresAt.isAfter(now) || !endTime.isAfter(now))) {
            status = ReservationStatus.EXPIRED;
            return true;
        }
        return false;
    }
}
