package com.arthur.labops.payment;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.common.BusinessException;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

@Service
public class PaymentQueryService {

    private static final Logger log = LoggerFactory.getLogger(PaymentQueryService.class);

    private final PaymentOrderRepository orderRepository;
    private final PaymentDispatchService dispatchService;
    private final CurrentUserService currentUserService;

    public PaymentQueryService(PaymentOrderRepository orderRepository,
                               PaymentDispatchService dispatchService,
                               CurrentUserService currentUserService) {
        this.orderRepository = orderRepository;
        this.dispatchService = dispatchService;
        this.currentUserService = currentUserService;
    }

    @Transactional(readOnly = true)
    public PaymentOrderResponse findOrder(String orderNo) {
        return PaymentOrderResponse.from(requireVisibleOrder(orderNo));
    }

    /**
     * 模拟“付款人在渠道 App 里完成付款”。
     *
     * <p>只靠订单状态校验不够：从让渠道扣款到回调返回之间，订单仍是
     * AWAITING_PAYMENT，第二次点击照样能通过同样的检查，并创建第二笔有自己 id 的
     * 真实交易，而回调幂等看不到它，对账还会报平。真正保证安全的是请求上稳定的
     * 幂等 key；这个状态校验只是在钱明显到账后诚实地返回 409。
     */
    public PaymentOrderResponse payThroughChannel(String orderNo) {
        PaymentOrder order = requirePayableOrder(orderNo);
        if (order.getStatus() != PaymentOrderStatus.AWAITING_PAYMENT) {
            throw BusinessException.conflict("PAYMENT_ORDER_NOT_PAYABLE", "订单当前状态不可支付");
        }
        String paymentKey = PaymentIdempotency.payment(orderNo);
        try {
            dispatchService.enqueue(
                    orderNo,
                    PaymentTransactionType.PAYMENT,
                    order.getAmountCents() - order.getPaidCents(),
                    paymentKey);
        } catch (DataIntegrityViolationException raced) {
            // 两次点击同时到达，都通过了预检查，由唯一索引选出胜者。落败的一方请求的
            // 意图现在已经存在，这正是它想要的。之所以在外面捕获，是因为入队事务在内部
            // 已经注定失败。做法和 PaymentCallbackIngest 一样：先确认 key 真的在，再判定
            // 为重复，这样无关的约束失败仍会暴露出来。
            if (dispatchService.hasIntent(paymentKey)) {
                log.info("Concurrent pay request joined the existing intent key={}", paymentKey);
            } else {
                throw raced;
            }
        }
        return PaymentOrderResponse.from(
                orderRepository.findByOrderNo(orderNo).orElseThrow(PaymentQueryService::orderNotFound));
    }

    /**
     * 付款的权限比查看窄。老师或管理员有正当理由查看学生的订单，但都无权动这个
     * 学生的钱，所以只有付款人自己能发起扣款。
     */
    @Transactional(readOnly = true)
    public PaymentOrder requirePayableOrder(String orderNo) {
        PaymentOrder order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(PaymentQueryService::orderNotFound);
        PlatformUser actor = currentUserService.getRequiredUser();
        if (!order.getPayerId().equals(actor.getId())) {
            throw BusinessException.forbidden("PAYMENT_ORDER_NOT_OWNED", "只能支付自己的订单");
        }
        return order;
    }

    @Transactional(readOnly = true)
    public PaymentOrder requireVisibleOrder(String orderNo) {
        PaymentOrder order = orderRepository.findByOrderNo(orderNo)
                .orElseThrow(PaymentQueryService::orderNotFound);
        PlatformUser actor = currentUserService.getRequiredUser();
        if (!order.getPayerId().equals(actor.getId())
                && actor.getRole() != UserRole.ADMIN
                && actor.getRole() != UserRole.TEACHER) {
            throw BusinessException.forbidden("PAYMENT_ORDER_NOT_VISIBLE", "只能查看自己的订单");
        }
        return order;
    }

    private static BusinessException orderNotFound() {
        return BusinessException.notFound("PAYMENT_ORDER_NOT_FOUND", "支付订单不存在");
    }
}
