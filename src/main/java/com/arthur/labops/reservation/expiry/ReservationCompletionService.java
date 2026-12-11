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
 * Closes confirmed reservations whose slot is over. Each one gets its own
 * transaction and takes the locks in the usual Equipment → Reservation order,
 * the same as approval, cancel and fault reporting.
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

    // READ_COMMITTED: the routing read above the equipment lock would otherwise
    // pin an InnoDB REPEATABLE READ snapshot, and sync() would then miss a
    // reservation confirmed by whoever held the lock while this one waited.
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
