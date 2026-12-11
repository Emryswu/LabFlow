package com.arthur.labops.reservation;

import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatusService;

/**
 * 关闭短付款窗口已过的预约，并把日程上的时段还回去。
 *
 * <p>和 {@code ReservationExpirationService} 对应：每个预约一个独立的 {@code REQUIRES_NEW}
 * 事务，加锁顺序同样是 Equipment &rarr; Reservation（最后再加支付订单），所以到点触发的
 * 截止处理永远不会和审批、取消或故障报修形成环。
 */
@Service
public class ReservationPaymentTimeoutService {

    private final ReservationRepository reservationRepository;
    private final EquipmentRepository equipmentRepository;
    private final EquipmentStatusService equipmentStatusService;
    private final AuditLogService auditLogService;
    private final ReservationPaymentGateway paymentGateway;

    public ReservationPaymentTimeoutService(ReservationRepository reservationRepository,
                                            EquipmentRepository equipmentRepository,
                                            EquipmentStatusService equipmentStatusService,
                                            AuditLogService auditLogService,
                                            ReservationPaymentGateway paymentGateway) {
        this.reservationRepository = reservationRepository;
        this.equipmentRepository = equipmentRepository;
        this.equipmentStatusService = equipmentStatusService;
        this.auditLogService = auditLogService;
        this.paymentGateway = paymentGateway;
    }

    // READ_COMMITTED：否则拿设备锁之前那次路由读会固定一个 InnoDB REPEATABLE READ
    // 快照，sync() 就看不到本事务等锁期间由持锁者确认的预约。
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean closeIfPaymentWindowElapsed(Long reservationId) {
        Long equipmentId = reservationRepository.findEquipmentIdById(reservationId).orElse(null);
        if (equipmentId == null) {
            return false;
        }

        equipmentRepository.findByIdForUpdate(equipmentId).orElse(null);
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        // 状态校验在实体上：付款刚到账后才触发的截止处理会看到 PAID 预约，什么都不做。
        boolean closed = reservation != null && reservation.closeIfPaymentWindowElapsed(Instant.now());
        if (closed) {
            paymentGateway.closeUnpaidOrder(reservationId);
            auditLogService.recordSystem(
                    "RESERVATION_PAYMENT_EXPIRED", "RESERVATION", reservationId, "支付超时关单，时段已释放");
            equipmentStatusService.sync(equipmentId);
        }
        return closed;
    }
}
