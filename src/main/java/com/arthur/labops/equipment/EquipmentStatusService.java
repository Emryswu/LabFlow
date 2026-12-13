package com.arthur.labops.equipment;

import java.time.Instant;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderStatus;

/**
 * 根据当前占用设备的东西重新计算设备状态，优先级从高到低：
 * RETIRED &gt; MAINTENANCE（有未关闭的工单让它下线）
 * &gt; IN_USE（有已确认的预约覆盖当前时间）&gt; AVAILABLE。
 */
@Service
public class EquipmentStatusService {

    private final EquipmentRepository equipmentRepository;
    private final FaultWorkOrderRepository workOrderRepository;
    private final ReservationRepository reservationRepository;

    public EquipmentStatusService(EquipmentRepository equipmentRepository,
                                  FaultWorkOrderRepository workOrderRepository,
                                  ReservationRepository reservationRepository) {
        this.equipmentRepository = equipmentRepository;
        this.workOrderRepository = workOrderRepository;
        this.reservationRepository = reservationRepository;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void sync(Long equipmentId) {
        Equipment equipment = equipmentRepository.findByIdForUpdate(equipmentId).orElse(null);
        if (equipment == null || equipment.getStatus() == EquipmentStatus.RETIRED) {
            return;
        }

        Instant now = Instant.now();
        // 只有让设备下线的工单才算数。学生报修按设计不影响设备使用；如果每张
        // 活跃工单都推出 MAINTENANCE，下一次定时同步就会把这个设计推翻。
        if (workOrderRepository.existsByEquipmentIdAndEquipmentTakenOfflineTrueAndStatusIn(
                equipmentId, WorkOrderStatus.ACTIVE)) {
            equipment.forceStatus(EquipmentStatus.MAINTENANCE);
            return;
        }
        // APPROVED（免费）和 PAID（已付款）是同一件事的两种已确认形态。
        // AWAITING_PAYMENT 占着时段，但不能算 IN_USE：还没付钱就没人在用这台设备，
        // 算成 IN_USE 会因为一个可能超时的订单挡住报废和故障报修。
        if (reservationRepository.existsByEquipmentIdAndStatusInAndStartTimeLessThanEqualAndEndTimeGreaterThan(
                equipmentId, ReservationStatuses.CONFIRMED, now, now)) {
            equipment.forceStatus(EquipmentStatus.IN_USE);
            return;
        }
        equipment.forceStatus(EquipmentStatus.AVAILABLE);
    }
}
