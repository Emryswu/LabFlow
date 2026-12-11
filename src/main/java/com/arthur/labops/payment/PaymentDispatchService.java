package com.arthur.labops.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.payment.channel.SimulatedPaymentChannel;
import com.arthur.labops.payment.reconcile.PaymentDiscrepancyTicketService;

/** 平台发给渠道的所有请求都从这里走。 */
@Service
public class PaymentDispatchService {

    private static final Logger log = LoggerFactory.getLogger(PaymentDispatchService.class);

    private enum Applicability {
        OWED,
        SPENT,
        DRIFTED
    }

    private final PaymentRequestRepository requestRepository;
    private final PaymentOrderRepository orderRepository;
    private final PaymentRequestStateService stateService;
    private final PaymentDiscrepancyTicketService ticketService;
    private final SimulatedPaymentChannel channel;
    private final ApplicationEventPublisher eventPublisher;

    public PaymentDispatchService(PaymentRequestRepository requestRepository,
                                  PaymentOrderRepository orderRepository,
                                  PaymentRequestStateService stateService,
                                  PaymentDiscrepancyTicketService ticketService,
                                  SimulatedPaymentChannel channel,
                                  ApplicationEventPublisher eventPublisher) {
        this.requestRepository = requestRepository;
        this.orderRepository = orderRepository;
        this.stateService = stateService;
        this.ticketService = ticketService;
        this.channel = channel;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public void abandonIntent(String idempotencyKey) {
        requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey)
                .filter(PaymentRequest::markObsolete)
                .ifPresent(request -> log.info("Outbound payment intent abandoned key={}", idempotencyKey));
    }

    @Transactional(readOnly = true)
    public boolean hasIntent(String idempotencyKey) {
        return requestRepository.findByIdempotencyKey(idempotencyKey).isPresent();
    }

    private Applicability applicability(PaymentRequest request) {
        PaymentOrder order = orderRepository.findByOrderNo(request.getOrderNo()).orElse(null);
        if (order == null) {
            return Applicability.SPENT;
        }
        if (request.getType() == PaymentTransactionType.REFUND) {
            long refundable = order.refundableCents();
            if (refundable <= 0) {
                return Applicability.SPENT;
            }
            return request.getAmountCents() <= refundable ? Applicability.OWED : Applicability.DRIFTED;
        }
        if (order.getStatus() != PaymentOrderStatus.AWAITING_PAYMENT) {
            return Applicability.SPENT;
        }
        return order.acceptsPayment(request.getAmountCents()) ? Applicability.OWED : Applicability.DRIFTED;
    }

    /**
     * 一个意图只记录一次。对已存在且未结清的意图再次请求时，会立即催它发送一次，
     * 而不是等定时重试扫描。
     *
     * <p>先锁订单行，用它作为该订单创建意图的互斥锁。不能改成锁请求行，因为那一行
     * 可能还不存在：对不存在的行做 {@code FOR UPDATE} 会加间隙锁，两个并发创建
     * 在插入时就会死锁。{@code idempotency_key} 上的唯一索引是最后一道防线。
     *
     * <p>加锁顺序是先 payment_order 再 payment_request，和回调路径一致。这里不能
     * 回头再去拿设备或预约的锁。
     */
    @Transactional
    public boolean enqueue(String orderNo, PaymentTransactionType type, long amountCents, String idempotencyKey) {
        orderRepository.findByOrderNoForUpdate(orderNo);
        PaymentRequest existing = requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey).orElse(null);
        if (existing != null) {
            log.info("Outbound payment request already queued key={} status={}",
                    idempotencyKey, existing.getStatus());
            if (!existing.isSettled()) {
                eventPublisher.publishEvent(new PaymentRequestQueuedEvent(idempotencyKey));
            }
            return false;
        }
        requestRepository.saveAndFlush(new PaymentRequest(orderNo, idempotencyKey, type, amountCents));
        eventPublisher.publishEvent(new PaymentRequestQueuedEvent(idempotencyKey));
        return true;
    }

    /**
     * 尝试发送一次。两个调用方可以安全地并发，因为它们带的是同一个渠道 key。
     * 完成写入也绑定在这一次具体的尝试上，所以如果有立即到达的回调先推进了请求，
     * 较早的渠道调用返回时也覆盖不了它。
     *
     * <p>故意不加事务，渠道调用期间也故意不持有行锁：同步回调会在另一个线程上到达，
     * 并且需要同一行，在这里持锁会让调用等自己。完成写入之后在自己的短事务里加锁。
     */
    public void attempt(String idempotencyKey) {
        PaymentRequest request = requestRepository.findByIdempotencyKey(idempotencyKey).orElse(null);
        if (request == null || request.isSettled()) {
            return;
        }
        Applicability applicability = applicability(request);
        if (applicability != Applicability.OWED) {
            log.info("Outbound payment request no longer applies key={} type={} orderNo={} verdict={}",
                    idempotencyKey, request.getType(), request.getOrderNo(), applicability);
            stateService.markObsolete(idempotencyKey);
            if (applicability == Applicability.DRIFTED) {
                ticketService.raiseOutboundHaltedTicket(request,
                        "金额已变化，请求所记金额 " + request.getAmountCents() + " 分不再与订单当前状态相符");
            }
            return;
        }

        String channelKey = request.channelKey();
        try {
            if (request.getType() == PaymentTransactionType.REFUND) {
                channel.refund(request.getOrderNo(), request.getAmountCents(), channelKey);
            } else {
                channel.charge(request.getOrderNo(), request.getAmountCents(), channelKey);
            }
            stateService.markSent(idempotencyKey, channelKey);
        } catch (RuntimeException exception) {
            log.warn("Outbound payment request failed key={} channelKey={} type={} orderNo={}",
                    idempotencyKey, channelKey, request.getType(), request.getOrderNo(), exception);
            PaymentRequest abandoned = stateService.markFailed(idempotencyKey, channelKey, exception.toString());
            if (abandoned != null) {
                ticketService.raiseOutboundFailureTicket(abandoned);
            }
        }
    }
}
