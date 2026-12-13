package com.arthur.labops.equipment;

import java.util.List;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.workorder.FaultWorkOrderRepository;
import com.arthur.labops.workorder.WorkOrderCategory;
import com.arthur.labops.workorder.WorkOrderStatus;

@Service
public class EquipmentService {

    /** 未结清的预约会阻止报废，包括资金还在途中的那些。 */
    private static final Set<ReservationStatus> OPEN_RESERVATIONS = ReservationStatuses.OPEN;
    private static final Set<WorkOrderStatus> ACTIVE_FAULT_WORK_ORDERS = WorkOrderStatus.ACTIVE;

    private final EquipmentRepository equipmentRepository;
    private final ReservationRepository reservationRepository;
    private final FaultWorkOrderRepository workOrderRepository;
    private final CurrentUserService currentUserService;
    private final AuditLogService auditLogService;
    private final EquipmentStatusService equipmentStatusService;

    public EquipmentService(EquipmentRepository equipmentRepository,
                            ReservationRepository reservationRepository,
                            FaultWorkOrderRepository workOrderRepository,
                            CurrentUserService currentUserService,
                            AuditLogService auditLogService,
                            EquipmentStatusService equipmentStatusService) {
        this.equipmentRepository = equipmentRepository;
        this.reservationRepository = reservationRepository;
        this.workOrderRepository = workOrderRepository;
        this.currentUserService = currentUserService;
        this.auditLogService = auditLogService;
        this.equipmentStatusService = equipmentStatusService;
    }

    @Transactional
    public EquipmentResponse create(CreateEquipmentRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        String code = request.code().trim().toUpperCase();
        if (equipmentRepository.existsByCode(code)) {
            throw BusinessException.conflict("EQUIPMENT_CODE_EXISTS", "设备编号已存在");
        }
        Equipment equipment = new Equipment(
                code,
                request.name().trim(),
                request.category().trim(),
                request.location().trim(),
                normalize(request.manufacturer()),
                normalize(request.model()),
                normalize(request.responsiblePerson()),
                request.purchaseDate(),
                normalize(request.description()));
        if (request.hourlyPriceCents() != null) {
            equipment.setHourlyPriceCents(request.hourlyPriceCents());
        }
        Equipment saved = equipmentRepository.save(equipment);
        auditLogService.record(actor, "EQUIPMENT_CREATED", "EQUIPMENT", saved.getId(),
                "创建设备 " + saved.getCode());
        return EquipmentResponse.from(saved);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public EquipmentResponse update(Long id, UpdateEquipmentRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        Equipment equipment = equipmentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        if (equipment.getStatus() == EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_RETIRED", "已退役设备不能修改");
        }
        equipment.updateProfile(
                request.name().trim(),
                request.category().trim(),
                request.location().trim(),
                normalize(request.manufacturer()),
                normalize(request.model()),
                normalize(request.responsiblePerson()),
                request.purchaseDate(),
                normalize(request.description()));
        if (request.hourlyPriceCents() != null) {
            equipment.setHourlyPriceCents(request.hourlyPriceCents());
        }
        auditLogService.record(actor, "EQUIPMENT_UPDATED", "EQUIPMENT", equipment.getId(),
                "更新设备 " + equipment.getCode());
        return EquipmentResponse.from(equipment);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public EquipmentResponse retire(Long id) {
        PlatformUser actor = currentUserService.getRequiredUser();
        Equipment equipment = equipmentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        if (equipment.getStatus() == EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_ALREADY_RETIRED", "设备已退役");
        }
        if (equipment.getStatus() == EquipmentStatus.IN_USE) {
            throw BusinessException.conflict("EQUIPMENT_IN_USE", "使用中的设备不能退役，请先完成预约");
        }
        if (equipment.getStatus() == EquipmentStatus.MAINTENANCE) {
            throw BusinessException.conflict(
                    "EQUIPMENT_IN_MAINTENANCE", "维护中的设备不能退役，请先关闭工单");
        }
        // 查询操作人时可能已经在 MySQL 里建立了快照，之后才拿到设备锁。
        // 用加锁读，才能看到上一个持锁者提交的故障。
        if (workOrderRepository.findFirstByEquipmentIdAndCategoryAndStatusIn(
                id, WorkOrderCategory.FAULT, ACTIVE_FAULT_WORK_ORDERS).isPresent()) {
            throw BusinessException.conflict(
                    "EQUIPMENT_HAS_OPEN_WORK_ORDERS", "存在未关闭的故障工单，请先取消或关闭工单后再退役");
        }
        List<Reservation> open = reservationRepository.findByEquipmentIdAndStatusInForUpdate(
                id, OPEN_RESERVATIONS);
        if (!open.isEmpty()) {
            throw BusinessException.conflict(
                    "EQUIPMENT_HAS_OPEN_RESERVATIONS", "存在未关闭的预约（含待支付、已支付、退款中），请先取消或完成后再退役");
        }
        equipment.retire();
        auditLogService.record(actor, "EQUIPMENT_RETIRED", "EQUIPMENT", equipment.getId(),
                "退役设备 " + equipment.getCode());
        return EquipmentResponse.from(equipment);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public EquipmentResponse restore(Long id) {
        PlatformUser actor = currentUserService.getRequiredUser();
        Equipment equipment = equipmentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        // 和 retire() 的前置条件对应。Equipment.restoreFromRetired 抛的是
        // IllegalStateException，没有处理器映射它，会变成 500 并打一条
        // "Unhandled server exception" 的 ERROR 日志，而这其实是客户端造成的冲突。
        // 实体上的每个状态校验，在这里都要先有一个 BusinessException 挡在前面；
        // 实体内的检查作为第二道防线保留。
        if (equipment.getStatus() != EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_NOT_RETIRED", "仅已退役设备可恢复");
        }
        equipment.restoreFromRetired();
        equipmentStatusService.sync(equipment.getId());
        auditLogService.record(actor, "EQUIPMENT_RESTORED", "EQUIPMENT", equipment.getId(),
                "恢复设备 " + equipment.getCode());
        return EquipmentResponse.from(equipment);
    }

    @Transactional(readOnly = true)
    public Page<EquipmentResponse> findAll(EquipmentStatus status, String category,
                                           String keyword, Pageable pageable) {
        Specification<Equipment> specification = (root, query, builder) -> builder.conjunction();
        if (status != null) {
            specification = specification.and((root, query, builder) -> builder.equal(root.get("status"), status));
        }
        if (category != null && !category.isBlank()) {
            String normalized = category.trim().toLowerCase();
            specification = specification.and((root, query, builder) ->
                    builder.equal(builder.lower(root.get("category")), normalized));
        }
        if (keyword != null && !keyword.isBlank()) {
            String pattern = "%" + keyword.trim().toLowerCase() + "%";
            specification = specification.and((root, query, builder) -> builder.or(
                    builder.like(builder.lower(root.get("code")), pattern),
                    builder.like(builder.lower(root.get("name")), pattern),
                    builder.like(builder.lower(root.get("location")), pattern)));
        }
        return equipmentRepository.findAll(specification, pageable).map(EquipmentResponse::from);
    }

    /**
     * 列表类别筛选的选项。和 {@link #findAll} 分开，这样状态筛选或分页边界
     * 永远不会把用户能选的类别藏起来。
     */
    @Transactional(readOnly = true)
    public List<String> findCategories() {
        return equipmentRepository.findDistinctCategories();
    }

    private String normalize(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
