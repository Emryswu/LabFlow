package com.arthur.labops.payment;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.payment.PaymentRequest.Applicability;
import com.arthur.labops.payment.reconcile.PaymentDiscrepancyTicketService;

/**
 * 在一个新事务里写入一次出站发送尝试的结果。
 *
 * <p>渠道调用本身执行时没有打开数据库事务。完成写入以实际发出的渠道 key 为条件：
 * 同步回调可能在 #0 调用返回之前就拒绝了 #0 并把请求推进到 #1，这时 #0 不能再把
 * 更新的状态覆盖成 SENT 或 FAILED。
 *
 * <p>这个条件只有在行锁下才有意义。普通读会沿用自己的 REPEATABLE READ 快照，key
 * 校验比对的可能是已被其他事务推进过的渠道尝试，而 Hibernate 发出的整行 UPDATE
 * 会把旧的 {@code channel_attempt} 写回去：请求被结成 SENT，从此退出重试扫描。
 */
@Service
public class PaymentRequestStateService {

    private final PaymentRequestRepository requestRepository;
    private final PaymentOrderRepository orderRepository;
    private final EquipmentRepository equipmentRepository;
    private final PaymentDiscrepancyTicketService ticketService;

    public PaymentRequestStateService(PaymentRequestRepository requestRepository,
                                      PaymentOrderRepository orderRepository,
                                      EquipmentRepository equipmentRepository,
                                      PaymentDiscrepancyTicketService ticketService) {
        this.requestRepository = requestRepository;
        this.orderRepository = orderRepository;
        this.equipmentRepository = equipmentRepository;
        this.ticketService = ticketService;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markSent(String idempotencyKey, String expectedChannelKey) {
        PaymentRequest request = requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey).orElse(null);
        if (request == null || request.isSettled() || !request.matchesChannelKey(expectedChannelKey)) {
            return false;
        }
        request.markSent();
        return true;
    }

    /** @return 意图仍待发送且现在已被放弃时为 true */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markObsolete(String idempotencyKey) {
        return requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey)
                .map(PaymentRequest::markObsolete)
                .orElse(false);
    }

    /**
     * 作废和差账工单必须一起提交。先锁设备再锁订单和出站请求，与回调顺序一致，
     * 也使工单插入时的设备外键检查不会阻塞在另一个事务上。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void stopAfterAmountDrift(PaymentRequest attempted) {
        var routing = orderRepository.findRoutingByOrderNo(attempted.getOrderNo()).orElseThrow();
        equipmentRepository.findByIdForUpdate(routing.getEquipmentId()).orElseThrow();
        PaymentOrder order = orderRepository.findByOrderNoForUpdate(attempted.getOrderNo()).orElseThrow();
        PaymentRequest request = requestRepository.findByIdempotencyKeyForUpdate(attempted.getIdempotencyKey())
                .orElseThrow();
        Applicability applicability = request.applicabilityTo(order);
        if (applicability == Applicability.OWED || !request.markObsolete()) {
            return;
        }
        if (applicability == Applicability.DRIFTED) {
            ticketService.raiseOutboundHaltedTicketInCurrentTransaction(request,
                    "金额已变化，请求所记金额 " + request.getAmountCents() + " 分不再与订单当前状态相符");
        }
    }

    /** @return 这次失败用尽了重试预算时返回该请求，否则返回 null */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentRequest markFailed(String idempotencyKey, String expectedChannelKey, String error) {
        PaymentRequest request = requestRepository.findByIdempotencyKeyForUpdate(idempotencyKey).orElse(null);
        if (request == null || request.isSettled() || !request.matchesChannelKey(expectedChannelKey)) {
            return null;
        }
        return request.markFailed(error) ? request : null;
    }
}
