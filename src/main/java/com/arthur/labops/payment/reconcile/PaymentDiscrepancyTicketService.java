package com.arthur.labops.payment.reconcile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.payment.PaymentOrder;
import com.arthur.labops.payment.PaymentOrderRepository;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.user.SystemAccountInitializer;
import com.arthur.labops.workorder.FaultWorkOrder;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderPriority;

/**
 * 把对账发现的问题变成工单，复用故障工单表，而不是再搞一套工单系统。
 *
 * <p>差错工单从不设置 {@code equipmentTakenOffline}：账对不上和设备能不能用毫无关系，
 * 把设备推到 MAINTENANCE 会因为一个记账问题取消无辜的预约。
 */
@Service
public class PaymentDiscrepancyTicketService {

    public static final String OUTBOUND_KEY_PREFIX = "outbound|";
    private static final long HIGH_PRIORITY_DELTA_CENTS = 10_000L;
    private static final Logger log = LoggerFactory.getLogger(PaymentDiscrepancyTicketService.class);

    private final FaultWorkOrderRepository workOrderRepository;
    private final PaymentOrderRepository orderRepository;
    private final EquipmentRepository equipmentRepository;
    private final PlatformUserRepository userRepository;
    private final AuditLogService auditLogService;

    public PaymentDiscrepancyTicketService(FaultWorkOrderRepository workOrderRepository,
                                           PaymentOrderRepository orderRepository,
                                           EquipmentRepository equipmentRepository,
                                           PlatformUserRepository userRepository,
                                           AuditLogService auditLogService) {
        this.workOrderRepository = workOrderRepository;
        this.orderRepository = orderRepository;
        this.equipmentRepository = equipmentRepository;
        this.userRepository = userRepository;
        this.auditLogService = auditLogService;
    }

    /**
     * 每张工单一个独立事务：一条无法对应的差错（平台从没见过的订单号）不能把这份账单
     * 其余部分已经生成的工单一起回滚。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean raiseTicket(ReconciliationDiscrepancy discrepancy) {
        PaymentOrder order = orderRepository.findByOrderNo(discrepancy.orderNo()).orElse(null);
        if (order == null) {
            // 渠道结算了一个本平台从未开出的订单号。没有设备可以挂工单，所以只记审计日志。
            auditLogService.recordSystem("RECONCILIATION_UNKNOWN_ORDER", "PAYMENT", null,
                    "渠道账单出现未知订单号 " + discrepancy.orderNo() + "：" + discrepancy.detail());
            log.warn("Reconciliation found unknown order in channel bill orderNo={}", discrepancy.orderNo());
            return false;
        }
        Equipment equipment = equipmentRepository.findById(order.getEquipmentId()).orElse(null);
        if (equipment == null) {
            auditLogService.recordSystem("RECONCILIATION_UNKNOWN_EQUIPMENT", "PAYMENT", order.getReservationId(),
                    "订单 " + discrepancy.orderNo() + " 对应设备不存在：" + discrepancy.detail());
            return false;
        }

        // 常见情况的快速路径；真正保证每个问题只有一张工单的是下面的唯一索引，
        // 违反唯一约束由调用方处理。
        if (workOrderRepository.existsByDiscrepancyKey(discrepancy.key())) {
            log.debug("Discrepancy ticket already exists key={}", discrepancy.key());
            return false;
        }
        PlatformUser systemReporter = requireSystemReporter();

        FaultWorkOrder ticket = FaultWorkOrder.discrepancy(
                equipment,
                systemReporter.getId(),
                discrepancy.key(),
                "[对账差异] 订单 " + discrepancy.orderNo(),
                discrepancy.settlementDate() + " 账单对账不平（" + discrepancy.type().name() + "）："
                        + discrepancy.detail() + "，差额 " + discrepancy.deltaCents() + " 分。",
                priorityFor(discrepancy));
        workOrderRepository.saveAndFlush(ticket);
        auditLogService.recordSystem("RECONCILIATION_DISCREPANCY", "WORK_ORDER", ticket.getId(),
                "对账差异工单：" + discrepancy.key());
        return true;
    }

    /**
     * 渠道始终没接受、重试预算已用尽的请求。真实的钱欠着或没人认领，也没有自动化路径
     * 可走了，所以变成一张以请求自己的幂等 key 为键的工单：不管之后任务再重试多少次，
     * 一个卡住的意图只对应一张工单。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean raiseOutboundFailureTicket(com.arthur.labops.payment.PaymentRequest request) {
        return raiseOutboundHaltedTicket(request, request.getType() + " 请求重试 " + request.getAttempts()
                + " 次仍未被渠道接受，最后错误：" + request.getLastError());
    }

    /**
     * 因为某种重试解决不了的原因而停下的出站请求。
     *
     * <p>重试用尽是一种原因；请求上的金额和订单应付金额对不上是另一种，而且更糟：
     * 平台无权去猜运营人员在系统外做的退款是否要替代它排队的那一笔。两者都用请求
     * 自己的 key，所以一个意图停下两次也只产生一张工单。
     *
     * <p>在独立事务中运行，所以调用方不能已经持有工单对应设备行的锁。持有这把锁的
     * 调用方（回调路径最先锁设备）必须改用
     * {@link #raiseOutboundHaltedTicketInCurrentTransaction}。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean raiseOutboundHaltedTicket(com.arthur.labops.payment.PaymentRequest request, String reason) {
        return writeOutboundHaltedTicket(request, reason);
    }

    /**
     * 同一张工单，但在调用方的事务里写入。
     *
     * <p>插入工单时，InnoDB 会对被引用的 {@code equipment} 行加共享锁来检查
     * {@code fk_work_order_equipment}。如果调用方已经持有这一行的排他锁
     * （{@code PaymentCallbackService} 最先就会拿这把锁），就会阻塞自己的嵌套事务，
     * 而嵌套事务要等外层提交才能结束。这是自己和自己死锁，只有等锁超时才会解开。
     *
     * <p>加入调用方的事务就能避免：锁已经被同一个事务持有，外键检查立即满足。代价是
     * 这里失败会让调用方一起回滚，而在回调路径上这正是我们想要的：一次既没生成工单、
     * 也没重新打开请求的拒绝，不应该被记为已处理。
     */
    @Transactional(propagation = Propagation.REQUIRED)
    public boolean raiseOutboundHaltedTicketInCurrentTransaction(
            com.arthur.labops.payment.PaymentRequest request, String reason) {
        return writeOutboundHaltedTicket(request, reason);
    }

    private boolean writeOutboundHaltedTicket(com.arthur.labops.payment.PaymentRequest request, String reason) {
        String key = OUTBOUND_KEY_PREFIX + request.getIdempotencyKey();
        if (workOrderRepository.existsByDiscrepancyKey(key)) {
            return false;
        }
        PaymentOrder order = orderRepository.findByOrderNo(request.getOrderNo()).orElse(null);
        Equipment equipment = order == null
                ? null
                : equipmentRepository.findById(order.getEquipmentId()).orElse(null);
        if (equipment == null) {
            auditLogService.recordSystem("PAYMENT_DISPATCH_ABANDONED", "PAYMENT", null,
                    "出站支付请求重试耗尽且无法定位设备：" + request.getIdempotencyKey());
            return false;
        }
        PlatformUser systemReporter = requireSystemReporter();
        FaultWorkOrder ticket = FaultWorkOrder.discrepancy(
                equipment,
                systemReporter.getId(),
                key,
                "[对账差异] 出站请求失败 " + request.getOrderNo(),
                request.getType() + " 请求金额 " + request.getAmountCents() + " 分未能完成：" + reason,
                WorkOrderPriority.HIGH);
        workOrderRepository.saveAndFlush(ticket);
        auditLogService.recordSystem("PAYMENT_DISPATCH_ABANDONED", "WORK_ORDER", ticket.getId(),
                "出站支付请求重试耗尽：" + request.getIdempotencyKey());
        return true;
    }

    private PlatformUser requireSystemReporter() {
        return userRepository.findByUsername(SystemAccountInitializer.SYSTEM_USERNAME)
                .orElseThrow(() -> new IllegalStateException("系统账号缺失，无法创建对账差异工单"));
    }

    private WorkOrderPriority priorityFor(ReconciliationDiscrepancy discrepancy) {
        long magnitude = Math.abs(discrepancy.deltaCents());
        if (discrepancy.type() == DiscrepancyType.MISSING_LOCALLY || magnitude >= HIGH_PRIORITY_DELTA_CENTS) {
            return WorkOrderPriority.HIGH;
        }
        return WorkOrderPriority.MEDIUM;
    }
}
