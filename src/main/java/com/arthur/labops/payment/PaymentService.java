package com.arthur.labops.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationPaymentGateway;

/**
 * 预约状态机进入账务的入口。
 *
 * <p>这里的每个方法都运行在调用方的事务里，并遵守调用方的加锁顺序
 * （Equipment &rarr; Reservation &rarr; PaymentOrder）。这里不会直接调用渠道：
 * 出站调用以事件形式发布，提交后才执行，所以回滚了的取消绝不会留下一笔在途退款。
 */
@Service
public class PaymentService implements ReservationPaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final PaymentOrderRepository orderRepository;
    private final PaymentDispatchService dispatchService;

    public PaymentService(PaymentOrderRepository orderRepository,
                          PaymentDispatchService dispatchService) {
        this.orderRepository = orderRepository;
        this.dispatchService = dispatchService;
    }

    /**
     * 订单号由预约 id 推出而不是随机生成，所以一个预约在整个生命周期里只有一个订单，
     * 重放同一场景得到的账单逐字节相同。
     */
    public static String orderNoFor(Long reservationId) {
        return String.format("LF%08d", reservationId);
    }

    @Override
    @Transactional
    public String openOrder(Reservation reservation, long amountCents) {
        String orderNo = orderNoFor(reservation.getId());
        PaymentOrder order = orderRepository.findByOrderNo(orderNo)
                .orElseGet(() -> orderRepository.save(new PaymentOrder(
                        orderNo,
                        reservation.getId(),
                        reservation.getEquipment().getId(),
                        reservation.getRequesterId(),
                        amountCents)));
        log.info("Payment order opened orderNo={} reservationId={} amountCents={}",
                orderNo, reservation.getId(), amountCents);
        return order.getOrderNo();
    }

    @Override
    @Transactional
    public void closeUnpaidOrder(Long reservationId) {
        PaymentOrder order = orderRepository.findByReservationIdForUpdate(reservationId).orElse(null);
        if (order == null || order.getStatus() != PaymentOrderStatus.AWAITING_PAYMENT) {
            return;
        }
        order.close();
        // 这个订单永远不会再付款了，所以扣款意图作废。如果留着，重试任务会在预约
        // 释放很久之后还一直把它发给渠道。
        dispatchService.abandonIntent(PaymentIdempotency.payment(order.getOrderNo()));
        log.info("Payment order closed unpaid orderNo={} reservationId={}", order.getOrderNo(), reservationId);
    }

    @Override
    @Transactional
    public boolean requestFullRefund(Long reservationId) {
        PaymentOrder order = orderRepository.findByReservationIdForUpdate(reservationId).orElseThrow();
        long refundable = order.refundableCents();
        if (refundable <= 0) {
            return false;
        }
        // 持久化并带 key。渠道调用在本事务提交后才发生，失败了会重试而不是丢掉。
        // 一笔根本没发出去的退款，对账是发现不了的：双方都没有它，所以两边账是平的。
        dispatchService.enqueue(
                order.getOrderNo(),
                PaymentTransactionType.REFUND,
                refundable,
                PaymentIdempotency.cancellationRefund(order.getOrderNo()));
        return true;
    }
}
