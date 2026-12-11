package com.arthur.labops.reservation.expiry;

import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;

/**
 * 关闭时段已结束的已确认预约。每个预约一个独立事务，按惯常的
 * Equipment → Reservation 顺序加锁，和审批、取消、故障报修一致。
 */
@Service
public class ReservationCompletionService {

    private final ReservationRepository reservationRepository;
    private final EquipmentRepository equipmentRepository;
    private final EquipmentStatusService equipmentStatusService;
    private final AuditLogService auditLogService;

    public ReservationCompletionService(ReservationRepository reservationRepository,
                                        EquipmentRepository equipmentRepository,
                                        EquipmentStatusService equipmentStatusService,
                                        AuditLogService auditLogService) {
        this.reservationRepository = reservationRepository;
        this.equipmentRepository = equipmentRepository;
        this.equipmentStatusService = equipmentStatusService;
        this.auditLogService = auditLogService;
    }

    // READ_COMMITTED：否则拿设备锁之前那次路由读会固定一个 InnoDB REPEATABLE READ
    // 快照，sync() 就看不到本事务等锁期间由持锁者确认的预约。
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public boolean completeIfEnded(Long reservationId, Instant now) {
        Long equipmentId = reservationRepository.findEquipmentIdById(reservationId).orElse(null);
        if (equipmentId == null) {
            return false;
        }

        equipmentRepository.findByIdForUpdate(equipmentId).orElse(null);
        Reservation reservation = reservationRepository.findByIdForUpdate(reservationId).orElse(null);
        boolean completed = reservation != null && reservation.completeIfEnded(now);
        if (completed) {
            auditLogService.recordSystem(
                    "RESERVATION_AUTO_COMPLETED", "RESERVATION", reservationId, "预约时段已结束，自动完成");
            equipmentStatusService.sync(equipmentId);
        }
        return completed;
    }
}
