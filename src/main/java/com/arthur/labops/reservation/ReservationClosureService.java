package com.arthur.labops.reservation;

import java.time.Instant;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import com.arthur.labops.reservation.expiry.ReservationDeadlineEvent;
import com.arthur.labops.reservation.expiry.ReservationDeadlineKind;

/**
 * 让预约退出服务的唯一入口。
 *
 * <p>预约有两种被取消的方式：所有者主动取消，以及故障报修让设备下线、连带取消。
 * 一旦涉及钱，这两种方式对“取消意味着什么”必须保持一致。被故障报修取消的已付款预约，
 * 必须和用户自己取消的一样退款；如果这段状态流转在两处各写一份，迟早有一处会悄悄
 * 扣下学生的钱。
 *
 * <p>权限校验、审计、设备状态同步由调用方负责，调用方还必须已经持有
 * Equipment &rarr; Reservation 的锁。
 */
@Service
public class ReservationClosureService {

    private final ReservationPaymentGateway paymentGateway;
    private final ApplicationEventPublisher eventPublisher;

    public ReservationClosureService(ReservationPaymentGateway paymentGateway,
                                     ApplicationEventPublisher eventPublisher) {
        this.paymentGateway = paymentGateway;
        this.eventPublisher = eventPublisher;
    }

    public ReservationClosure close(Reservation reservation, Instant now) {
        // 已经用过的时段不退款，不管是谁要求：所有者，还是事后让设备下线的故障报修。
        if (reservation.isConfirmedAndEnded(now)) {
            return ReservationClosure.NOT_CLOSEABLE;
        }
        Instant paymentDeadline = reservation.getPaymentDeadline();
        switch (reservation.getStatus()) {
            case PENDING -> {
                reservation.cancel();
                eventPublisher.publishEvent(ReservationDeadlineEvent.disarm(
                        ReservationDeadlineKind.APPROVAL, reservation.getId(), reservation.getExpiresAt()));
                return ReservationClosure.CANCELLED;
            }
            case APPROVED -> {
                reservation.cancel();
                return ReservationClosure.CANCELLED;
            }
            case AWAITING_PAYMENT -> {
                // 没收过钱，所以直接关闭；但付款窗口已经没用了，要一起清掉。
                reservation.cancel();
                paymentGateway.closeUnpaidOrder(reservation.getId());
                eventPublisher.publishEvent(ReservationDeadlineEvent.disarm(
                        ReservationDeadlineKind.PAYMENT, reservation.getId(), paymentDeadline));
                return ReservationClosure.CANCELLED;
            }
            case PAID -> {
                if (!paymentGateway.requestFullRefund(reservation.getId())) {
                    reservation.completeRefund();
                    return ReservationClosure.CANCELLED;
                }
                // 时段现在就释放；预约保持打开，直到退款回调到达，这样账上永远不会出现
                // 预约已取消、钱却还停在渠道那边的情况。
                reservation.beginRefund();
                return ReservationClosure.REFUND_PENDING;
            }
            default -> {
                return ReservationClosure.NOT_CLOSEABLE;
            }
        }
    }
}
