package com.arthur.labops.workorder;

import java.util.Objects;

import org.springframework.stereotype.Component;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.payment.PaymentIdempotency;
import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.payment.PaymentRequest;
import com.arthur.labops.payment.PaymentRequestRepository;
import com.arthur.labops.payment.PaymentRequestStatus;
import com.arthur.labops.payment.PaymentTransactionType;
import com.arthur.labops.payment.reconcile.PaymentDiscrepancyTicketService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.user.PlatformUser;

/**
 * 管理员关闭一张支付差错工单时，如果这张工单是为渠道已放弃的取消退款生成的，
 * 对应预约还停在 REFUNDING。关闭工单意味着钱已经人工处理完了，所以在这里把预约
 * 推进到 CANCELLED。在调用方的事务里运行。
 */
@Component
class DiscrepancyRefundSettler {

    private final PaymentOrderRepository paymentOrderRepository;
    private final PaymentRequestRepository paymentRequestRepository;
    private final ReservationRepository reservationRepository;
    private final AuditLogService auditLogService;

    DiscrepancyRefundSettler(PaymentOrderRepository paymentOrderRepository,
                             PaymentRequestRepository paymentRequestRepository,
                             ReservationRepository reservationRepository,
                             AuditLogService auditLogService) {
        this.paymentOrderRepository = paymentOrderRepository;
        this.paymentRequestRepository = paymentRequestRepository;
        this.reservationRepository = reservationRepository;
        this.auditLogService = auditLogService;
    }

    void settleIfRefundHalted(PlatformUser actor, Equipment equipment, FaultWorkOrder workOrder) {
        PaymentRequest haltedRefund = findHaltedCancellationRefund(workOrder);
        if (haltedRefund == null) {
            return;
        }
        PaymentOrder order = paymentOrderRepository.findByOrderNo(haltedRefund.getOrderNo()).orElse(null);
        if (order == null || !Objects.equals(order.getEquipmentId(), equipment.getId())) {
            return;
        }
        Reservation reservation = reservationRepository.findByIdForUpdate(order.getReservationId()).orElse(null);
        if (reservation != null && reservation.getStatus() == ReservationStatus.REFUNDING) {
            reservation.completeRefund();
            auditLogService.record(actor, "RESERVATION_CANCELLED", "RESERVATION", reservation.getId(),
                    "差账工单 #" + workOrder.getId() + " 已关闭，退款核销完成");
        }
    }

    /** 工单的 key 指向一笔已放弃或已作废的取消退款时返回它，否则返回 null。 */
    private PaymentRequest findHaltedCancellationRefund(FaultWorkOrder workOrder) {
        String key = workOrder.getDiscrepancyKey();
        if (key == null || !key.startsWith(PaymentDiscrepancyTicketService.OUTBOUND_KEY_PREFIX)) {
            return null;
        }
        String idempotencyKey = key.substring(PaymentDiscrepancyTicketService.OUTBOUND_KEY_PREFIX.length());
        if (idempotencyKey.isBlank()) {
            return null;
        }
        return paymentRequestRepository.findByIdempotencyKey(idempotencyKey)
                .filter(request -> request.getType() == PaymentTransactionType.REFUND)
                .filter(request -> PaymentIdempotency.cancellationRefund(request.getOrderNo()).equals(idempotencyKey))
                .filter(request -> request.getStatus() == PaymentRequestStatus.ABANDONED
                        || request.getStatus() == PaymentRequestStatus.OBSOLETE)
                .orElse(null);
    }
}
