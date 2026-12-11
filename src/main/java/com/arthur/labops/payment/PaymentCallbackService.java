package com.arthur.labops.payment;

import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.payment.reconcile.PaymentDiscrepancyTicketService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.expiry.ReservationDeadlineEvent;
import com.arthur.labops.reservation.expiry.ReservationDeadlineKind;

/**
 * 处理一次渠道回调，涉及资金变动的部分只生效一次。
 *
 * <p>本类中的加锁顺序始终是 equipment → reservation → payment_order
 * → payment_request。下面任何代码都不能在已持有某把锁后再去拿顺序更靠前的锁，
 * 也不能把需要这些行的工作交给另一个独立事务。
 */
@Service
public class PaymentCallbackService {

    private static final Logger log = LoggerFactory.getLogger(PaymentCallbackService.class);

    private final PaymentOrderRepository orderRepository;
    private final PaymentTransactionRepository transactionRepository;
    private final ReservationRepository reservationRepository;
    private final EquipmentRepository equipmentRepository;
    private final EquipmentStatusService equipmentStatusService;
    private final AuditLogService auditLogService;
    private final ApplicationEventPublisher eventPublisher;
    private final PaymentDispatchService dispatchService;
    private final PaymentRequestRepository requestRepository;
    private final PaymentDiscrepancyTicketService ticketService;
    private final TransactionTemplate transactionTemplate;

    public PaymentCallbackService(PaymentOrderRepository orderRepository,
                                  PaymentTransactionRepository transactionRepository,
                                  ReservationRepository reservationRepository,
                                  EquipmentRepository equipmentRepository,
                                  EquipmentStatusService equipmentStatusService,
                                  AuditLogService auditLogService,
                                  ApplicationEventPublisher eventPublisher,
                                  PaymentDispatchService dispatchService,
                                  PaymentRequestRepository requestRepository,
                                  PaymentDiscrepancyTicketService ticketService,
                                  TransactionTemplate transactionTemplate) {
        this.orderRepository = orderRepository;
        this.transactionRepository = transactionRepository;
        this.reservationRepository = reservationRepository;
        this.equipmentRepository = equipmentRepository;
        this.equipmentStatusService = equipmentStatusService;
        this.auditLogService = auditLogService;
        this.eventPublisher = eventPublisher;
        this.dispatchService = dispatchService;
        this.requestRepository = requestRepository;
        this.ticketService = ticketService;
        this.transactionTemplate = transactionTemplate;
    }

    public PaymentCallbackResult handle(PaymentCallbackRequest request) {
        // 加锁前只读取不会变的路由字段。如果在这里加载 PaymentOrder 实体，并发回调
        // 持有这行时，持久化上下文里会留下一个旧版本；之后的 FOR UPDATE 会直接返回
        // 这个已托管的实例，而不是加载新提交的版本。
        PaymentOrderRepository.Routing routing = orderRepository.findRoutingByOrderNo(request.orderNo())
                .orElseThrow(() -> BusinessException.notFound("PAYMENT_ORDER_NOT_FOUND", "支付订单不存在"));

        return transactionTemplate.execute(status -> handleInTransaction(request, routing));
    }

    private PaymentCallbackResult handleInTransaction(PaymentCallbackRequest request,
                                                       PaymentOrderRepository.Routing routing) {
        LockedTargets locked = lockTargets(request.orderNo(), routing);
        PaymentOrder order = locked.order();

        if (!request.succeeded()) {
            return handleUnsuccessfulCallback(request, order);
        }
        if (isReplay(request)) {
            return new PaymentCallbackResult(request.orderNo(), false, order.getStatus());
        }
        if (!amountIsCoherent(request, order)) {
            return rejectOnAmountMismatch(request, order);
        }

        recordTransaction(request);
        applyToLedgerAndReservation(request, order, locked.reservation(), Instant.now());
        equipmentStatusService.sync(order.getEquipmentId());

        log.info("Payment callback recorded orderNo={} type={} amountCents={} orderStatus={}",
                request.orderNo(), request.type(), request.amountCents(), order.getStatus());
        return new PaymentCallbackResult(request.orderNo(), true, order.getStatus());
    }

    private LockedTargets lockTargets(String orderNo, PaymentOrderRepository.Routing routing) {
        equipmentRepository.findByIdForUpdate(routing.getEquipmentId());
        Reservation reservation = reservationRepository.findByIdForUpdate(routing.getReservationId())
                .orElseThrow(() -> BusinessException.notFound("RESERVATION_NOT_FOUND", "预约不存在"));
        PaymentOrder order = orderRepository.findByOrderNoForUpdate(orderNo)
                .orElseThrow(() -> BusinessException.notFound("PAYMENT_ORDER_NOT_FOUND", "支付订单不存在"));
        return new LockedTargets(reservation, order);
    }

    private PaymentCallbackResult handleUnsuccessfulCallback(PaymentCallbackRequest request, PaymentOrder order) {
        auditLogService.recordSystem("PAYMENT_CALLBACK_UNSUCCESSFUL", "RESERVATION",
                order.getReservationId(),
                "渠道回调状态为 " + request.status() + "，订单号 " + request.orderNo() + "，不计入流水");
        log.info("Payment callback ignored, channel status={} orderNo={} attemptKey={}",
                request.status(), request.orderNo(), request.idempotencyKey());
        reopenRejectedRequest(request);
        return new PaymentCallbackResult(request.orderNo(), false, order.getStatus());
    }

    private boolean isReplay(PaymentCallbackRequest request) {
        // 拿到行锁之后再做非加锁读，避免对不存在的 key 加 next-key 锁。
        if (transactionRepository.findByIdempotencyKey(request.idempotencyKey()).isPresent()) {
            log.info("Payment callback ignored as replay orderNo={} idempotencyKey={}",
                    request.orderNo(), request.idempotencyKey());
            return true;
        }
        return false;
    }

    private PaymentCallbackResult rejectOnAmountMismatch(PaymentCallbackRequest request, PaymentOrder order) {
        auditLogService.recordSystem("PAYMENT_CALLBACK_AMOUNT_REJECTED", "RESERVATION",
                order.getReservationId(),
                "渠道回调金额 " + request.amountCents() + " 分与订单不符（" + request.type()
                        + "，订单号 " + request.orderNo() + "，待付 " + order.outstandingCents()
                        + " 分，可退 " + order.refundableCents() + " 分），不计入流水");
        log.warn("Payment callback rejected on amount orderNo={} type={} amountCents={}",
                request.orderNo(), request.type(), request.amountCents());
        return new PaymentCallbackResult(request.orderNo(), false, order.getStatus());
    }

    private void recordTransaction(PaymentCallbackRequest request) {
        transactionRepository.saveAndFlush(new PaymentTransaction(
                request.orderNo(),
                request.idempotencyKey(),
                request.type(),
                request.amountCents(),
                request.channelTxnId(),
                request.status(),
                request.occurredAt()));
    }

    private boolean amountIsCoherent(PaymentCallbackRequest request, PaymentOrder order) {
        if (request.type() == PaymentTransactionType.REFUND) {
            return order.acceptsRefund(request.amountCents());
        }
        if (order.getStatus() == PaymentOrderStatus.CLOSED) {
            return order.acceptsLatePayment(request.amountCents());
        }
        return order.acceptsPayment(request.amountCents());
    }

    /**
     * 只重新打开<em>当前</em>渠道 key 正是这次 FAILED 结果所指的那条请求。这覆盖了
     * 延迟到达的 SENT 回调、同步返回的 PENDING 回调，以及传输失败把请求置为 FAILED
     * 之后才来的明确答复。第一次拒绝把 #0 推进到 #1 后，任何重复或延迟的 #0 拒绝都
     * 不再匹配，变成空操作。
     *
     * <p>候选请求先加锁再筛选，而不是先筛选再加锁。如果在不加锁的读上选中一行、再去
     * 锁它，中间可能有一次完成写入把请求结清，这个事务就会基于过期的值重新打开一条
     * 已经有结论的请求。按 id 顺序加锁，避免同一订单上的两个回调互相死锁。
     *
     * <p>重试次数用尽时的工单在本事务里写，而不是嵌套事务：本事务独占持有设备行，
     * 而插入工单时的外键检查也需要这一行。
     */
    private void reopenRejectedRequest(PaymentCallbackRequest request) {
        PaymentRequest outbound = findMatchingOutboundRequest(request);
        if (outbound == null) {
            log.info("Ignoring stale or unowned channel rejection orderNo={} callbackKey={}",
                    request.orderNo(), request.idempotencyKey());
            return;
        }

        String reason = "渠道回调状态 " + request.status() + "，交易号 " + request.channelTxnId();
        if (outbound.reopenAfterChannelRejection(reason)) {
            log.info("Outbound payment request reopened after channel rejection key={} channelAttempt={}",
                    outbound.getIdempotencyKey(), outbound.getChannelAttempt());
            eventPublisher.publishEvent(new PaymentRequestQueuedEvent(outbound.getIdempotencyKey()));
        } else if (outbound.getStatus() == PaymentRequestStatus.ABANDONED) {
            ticketService.raiseOutboundHaltedTicketInCurrentTransaction(outbound, reason + "，重试预算已用尽");
        }
    }

    private PaymentRequest findMatchingOutboundRequest(PaymentCallbackRequest request) {
        return requestRepository.findByOrderNoForUpdateOrderByIdAsc(request.orderNo()).stream()
                .filter(candidate -> candidate.getType() == request.type())
                .filter(candidate -> candidate.matchesChannelKey(request.idempotencyKey()))
                .findFirst()
                .orElse(null);
    }

    private void applyToLedgerAndReservation(PaymentCallbackRequest request,
                                             PaymentOrder order,
                                             Reservation reservation,
                                             Instant now) {
        if (request.type() == PaymentTransactionType.PAYMENT) {
            applyPayment(request, order, reservation);
        } else {
            applyRefund(request, order, reservation, now);
        }
    }

    private void applyPayment(PaymentCallbackRequest request, PaymentOrder order, Reservation reservation) {
        if (order.getStatus() == PaymentOrderStatus.CLOSED) {
            applyLatePayment(request, order, reservation);
            return;
        }
        Instant paymentDeadline = reservation.getPaymentDeadline();
        order.applyPayment(request.amountCents());
        if (reservation.getStatus() == ReservationStatus.AWAITING_PAYMENT) {
            reservation.markPaid();
            eventPublisher.publishEvent(ReservationDeadlineEvent.disarm(
                    ReservationDeadlineKind.PAYMENT, reservation.getId(), paymentDeadline));
        }
        auditLogService.recordSystem("PAYMENT_SUCCEEDED", "RESERVATION", reservation.getId(),
                "支付成功 订单号 " + order.getOrderNo() + "，金额 " + request.amountCents() + " 分");
    }

    private void applyRefund(PaymentCallbackRequest request,
                             PaymentOrder order,
                             Reservation reservation,
                             Instant now) {
        order.applyRefund(request.amountCents());
        // 能否取消由实体自己判断。传入的是处理时间而不是 occurredAt；三行都已经锁住了。
        if (order.getStatus() == PaymentOrderStatus.REFUNDED
                && reservation.cancelOnFullRefundIfNotStarted(now)) {
            auditLogService.recordSystem("RESERVATION_CANCELLED", "RESERVATION", reservation.getId(),
                    "渠道全额退款到账，自动取消预约 订单号 " + order.getOrderNo());
        }
        auditLogService.recordSystem("REFUND_SUCCEEDED", "RESERVATION", reservation.getId(),
                "退款到账 订单号 " + order.getOrderNo() + "，金额 " + request.amountCents() + " 分");
    }

    private void applyLatePayment(PaymentCallbackRequest request, PaymentOrder order, Reservation reservation) {
        order.applyLatePayment(request.amountCents());
        dispatchService.enqueue(
                order.getOrderNo(),
                PaymentTransactionType.REFUND,
                request.amountCents(),
                PaymentIdempotency.latePaymentRefund(order.getOrderNo()));
        auditLogService.recordSystem("PAYMENT_ARRIVED_LATE", "RESERVATION", reservation.getId(),
                "支付在窗口关闭后到账 订单号 " + order.getOrderNo() + "，金额 " + request.amountCents()
                        + " 分，已发起补偿退款");
    }

    private record LockedTargets(Reservation reservation, PaymentOrder order) {
    }
}
