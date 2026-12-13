package com.arthur.labops.workorder;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.arthur.labops.audit.AuditLogService;
import com.arthur.labops.common.BusinessException;
import com.arthur.labops.equipment.Equipment;
import com.arthur.labops.equipment.EquipmentRepository;
import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.equipment.EquipmentStatusService;
import com.arthur.labops.reservation.Reservation;
import com.arthur.labops.reservation.ReservationClosure;
import com.arthur.labops.reservation.ReservationClosureService;
import com.arthur.labops.reservation.ReservationRepository;
import com.arthur.labops.reservation.ReservationStatus;
import com.arthur.labops.reservation.ReservationStatuses;
import com.arthur.labops.user.CurrentUserService;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.PlatformUserRepository;
import com.arthur.labops.user.UserRole;

/**
 * 故障报修及其维修流程，以及共用同一张表、只有管理员能处理的支付差错工单流程。
 *
 * <p>老师或管理员报修会立即让设备下线，并取消该设备上所有未关闭的预约（已付款的
 * 会退款）。学生报修只取消这个学生自己的预约。指派或认领工单也会让设备下线；
 * 关闭或取消工单后，由 {@link EquipmentStatusService#sync} 让设备恢复。
 */
@Service
public class WorkOrderService {

    private static final Set<WorkOrderStatus> ACTIVE_STATUSES = WorkOrderStatus.ACTIVE;

    /**
     * 故障报修需要处理的所有预约，包括涉及钱的。让设备下线时不能跳过已付款的预约，
     * 否则用户既没了设备，也没了钱。
     */
    private static final Set<ReservationStatus> OPEN_RESERVATIONS = ReservationStatuses.OPEN;

    private final EquipmentRepository equipmentRepository;
    private final FaultWorkOrderRepository workOrderRepository;
    private final ReservationRepository reservationRepository;
    private final PlatformUserRepository userRepository;
    private final CurrentUserService currentUserService;
    private final AuditLogService auditLogService;
    private final EquipmentStatusService equipmentStatusService;
    private final ReservationClosureService closureService;
    private final DiscrepancyRefundSettler discrepancyRefundSettler;

    public WorkOrderService(EquipmentRepository equipmentRepository,
                            FaultWorkOrderRepository workOrderRepository,
                            ReservationRepository reservationRepository,
                            PlatformUserRepository userRepository,
                            CurrentUserService currentUserService,
                            AuditLogService auditLogService,
                            EquipmentStatusService equipmentStatusService,
                            ReservationClosureService closureService,
                            DiscrepancyRefundSettler discrepancyRefundSettler) {
        this.equipmentRepository = equipmentRepository;
        this.workOrderRepository = workOrderRepository;
        this.reservationRepository = reservationRepository;
        this.userRepository = userRepository;
        this.currentUserService = currentUserService;
        this.auditLogService = auditLogService;
        this.equipmentStatusService = equipmentStatusService;
        this.closureService = closureService;
        this.discrepancyRefundSettler = discrepancyRefundSettler;
    }

    // ---------------------------------------------------------------- 报修

    // 先查操作人再等设备锁。READ_COMMITTED 让锁后的报修检查读到前一个事务，
    // 无需为不存在的工单再加范围锁。
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WorkOrderResponse create(CreateWorkOrderRequest request) {
        PlatformUser reporter = currentUserService.getRequiredUser();
        Equipment equipment = lockReportableEquipment(request.equipmentId());

        boolean privileged = isPrivilegedReporter(reporter);
        int cancelledReservations = privileged
                ? takeEquipmentOffline(equipment, reporter)
                : cancelOwnOpenReservations(equipment.getId(), reporter);

        FaultWorkOrder saved = saveWorkOrder(equipment, reporter, request, privileged);
        auditLogService.record(reporter, "WORK_ORDER_CREATED", "WORK_ORDER", saved.getId(),
                buildCreationDetail(equipment, cancelledReservations));
        return WorkOrderResponse.from(saved);
    }

    private Equipment lockReportableEquipment(Long equipmentId) {
        Equipment equipment = equipmentRepository.findByIdForUpdate(equipmentId)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        if (equipment.getStatus() == EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_RETIRED", "已退役设备不能创建故障工单");
        }
        if (workOrderRepository.existsByEquipmentIdAndCategoryAndStatusIn(
                equipment.getId(), WorkOrderCategory.FAULT, ACTIVE_STATUSES)) {
            throw BusinessException.conflict("ACTIVE_WORK_ORDER_EXISTS", "该设备已有未关闭的故障工单");
        }
        return equipment;
    }

    private static boolean isPrivilegedReporter(PlatformUser actor) {
        return actor.getRole() == UserRole.ADMIN || actor.getRole() == UserRole.TEACHER;
    }

    private FaultWorkOrder saveWorkOrder(Equipment equipment, PlatformUser reporter,
                                         CreateWorkOrderRequest request, boolean privileged) {
        FaultWorkOrder workOrder = new FaultWorkOrder(
                equipment,
                reporter.getId(),
                reporter.getDisplayName(),
                request.title().trim(),
                request.description().trim(),
                request.priority());
        if (privileged) {
            // 只有有权限的人报修才会让设备保持下线。学生报修不影响设备使用，下一次 sync()
            // 运行后也必须保持这样。
            workOrder.markEquipmentTakenOffline();
        }
        return workOrderRepository.save(workOrder);
    }

    private static String buildCreationDetail(Equipment equipment, int cancelledReservations) {
        String detail = "设备 " + equipment.getCode() + " 报修";
        return cancelledReservations > 0
                ? detail + "，已取消冲突预约 " + cancelledReservations + " 条"
                : detail;
    }

    // ---------------------------------------------------------------- 认领

    /**
     * 技术员认领一张 SUBMITTED 状态的故障工单。行锁保证它是原子的：两个技术员同时认领时，
     * 后到的会收到 409。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WorkOrderResponse claim(Long id) {
        PlatformUser actor = requireClaimingTechnician();
        LockedWorkOrder locked = lockEquipmentAndWorkOrder(id);
        ensureClaimableFaultOrder(locked.workOrder());

        assignWorkOrder(locked.workOrder(), locked.equipment(), actor.getId(), actor);
        auditLogService.record(actor, "WORK_ORDER_CLAIMED", "WORK_ORDER", locked.workOrder().getId(),
                "维修员主动接单");
        return WorkOrderResponse.from(locked.workOrder());
    }

    private PlatformUser requireClaimingTechnician() {
        PlatformUser actor = currentUserService.getRequiredUser();
        if (actor.getRole() != UserRole.TECHNICIAN) {
            throw BusinessException.forbidden("WORK_ORDER_CLAIM_FORBIDDEN", "只有维修员可以主动接单");
        }
        if (!actor.isEnabled()) {
            throw BusinessException.forbidden("ASSIGNEE_DISABLED", "当前账号已停用");
        }
        return actor;
    }

    private static void ensureClaimableFaultOrder(FaultWorkOrder workOrder) {
        if (workOrder.getCategory() != WorkOrderCategory.FAULT) {
            throw BusinessException.forbidden(
                    "WORK_ORDER_CATEGORY_FORBIDDEN", "对账差异工单由管理员处理，不能进入维修员接单流程");
        }
        if (workOrder.getStatus() != WorkOrderStatus.SUBMITTED) {
            throw BusinessException.conflict("WORK_ORDER_ALREADY_CLAIMED", "工单已被接单或状态不可接");
        }
    }

    // ---------------------------------------------------------------- 推进流程

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WorkOrderResponse transition(Long id, TransitionWorkOrderRequest request) {
        PlatformUser actor = currentUserService.getRequiredUser();
        LockedWorkOrder locked = lockEquipmentAndWorkOrder(id);
        Equipment equipment = locked.equipment();
        FaultWorkOrder workOrder = locked.workOrder();

        WorkOrderStatus current = workOrder.getStatus();
        WorkOrderStatus target = request.targetStatus();
        if (workOrder.getCategory() == WorkOrderCategory.PAYMENT_DISCREPANCY) {
            return transitionPaymentDiscrepancy(actor, equipment, workOrder, current, target, request.assigneeId());
        }

        applyStandardTransition(actor, equipment, workOrder, current, target, request.assigneeId());
        syncEquipmentIfClosed(target, equipment.getId());
        auditLogService.record(actor, "WORK_ORDER_" + target.name(), "WORK_ORDER", workOrder.getId(),
                "工单从 " + current + " 流转到 " + target);
        return WorkOrderResponse.from(workOrder);
    }

    private void applyStandardTransition(PlatformUser actor, Equipment equipment, FaultWorkOrder workOrder,
                                         WorkOrderStatus current, WorkOrderStatus target, Long requestedAssigneeId) {
        if (!WorkOrderTransitions.faultAllows(current, target)) {
            throw BusinessException.conflict(
                    "INVALID_WORK_ORDER_TRANSITION", "工单不能从 " + current + " 流转到 " + target);
        }
        ensureTransitionAuthorized(actor, workOrder, target, requestedAssigneeId);
        if (target == WorkOrderStatus.ASSIGNED) {
            Long assigneeId = resolveAssigneeForAssignment(actor, requestedAssigneeId);
            assignWorkOrder(workOrder, equipment, assigneeId, actor);
        } else {
            workOrder.transitionTo(target);
        }
    }

    /**
     * 谁可以推进故障工单：
     * <ul>
     *   <li>管理员：指派给任意技术员、取消，以及处理任何故障工单。
     *       支付差错有自己的仅管理员流程。</li>
     *   <li>技术员：认领故障工单，通过这个接口只能指派给自己，只能处理指派给自己的工单，
     *       不能取消。</li>
     * </ul>
     */
    private void ensureTransitionAuthorized(PlatformUser actor, FaultWorkOrder workOrder,
                                            WorkOrderStatus target, Long requestedAssigneeId) {
        if (actor.getRole() == UserRole.ADMIN) {
            return;
        }
        if (actor.getRole() != UserRole.TECHNICIAN) {
            throw BusinessException.forbidden("WORK_ORDER_FORBIDDEN", "当前角色无权操作工单");
        }
        if (target == WorkOrderStatus.CANCELLED) {
            throw BusinessException.forbidden("WORK_ORDER_CANCEL_FORBIDDEN", "只有管理员可以取消工单");
        }
        if (target == WorkOrderStatus.ASSIGNED) {
            // 通过状态接口，技术员只能把工单指派给自己；平时用 /claim。
            if (workOrder.getStatus() != WorkOrderStatus.SUBMITTED) {
                throw BusinessException.conflict("WORK_ORDER_ALREADY_CLAIMED", "工单已被接单或状态不可接");
            }
            if (requestedAssigneeId != null && !Objects.equals(requestedAssigneeId, actor.getId())) {
                throw BusinessException.forbidden(
                        "WORK_ORDER_CLAIM_SELF_ONLY", "维修员只能将工单接给自己，不能指定其他维修员");
            }
            return;
        }
        if (!Objects.equals(workOrder.getAssigneeId(), actor.getId())) {
            throw BusinessException.forbidden("WORK_ORDER_NOT_ASSIGNED", "只能处理分配给自己的工单");
        }
    }

    private Long resolveAssigneeForAssignment(PlatformUser actor, Long requestedAssigneeId) {
        if (actor.getRole() == UserRole.TECHNICIAN) {
            return actor.getId();
        }
        return requireTechnicianAssignee(requestedAssigneeId);
    }

    private Long requireTechnicianAssignee(Long assigneeId) {
        if (assigneeId == null) {
            throw BusinessException.badRequest("ASSIGNEE_REQUIRED", "派单时必须指定维修人员");
        }
        PlatformUser assignee = userRepository.findById(assigneeId)
                .orElseThrow(() -> BusinessException.badRequest(
                        "ASSIGNEE_NOT_FOUND", "指定的维修人员不存在"));
        if (assignee.getRole() != UserRole.TECHNICIAN) {
            throw BusinessException.badRequest("ASSIGNEE_NOT_TECHNICIAN", "只能派给维修员角色");
        }
        if (!assignee.isEnabled()) {
            throw BusinessException.badRequest("ASSIGNEE_DISABLED", "该维修员账号已停用");
        }
        return assignee.getId();
    }

    private void syncEquipmentIfClosed(WorkOrderStatus target, Long equipmentId) {
        if (target == WorkOrderStatus.CLOSED || target == WorkOrderStatus.CANCELLED) {
            workOrderRepository.flush();
            equipmentStatusService.sync(equipmentId);
        }
    }

    private WorkOrderResponse transitionPaymentDiscrepancy(PlatformUser actor,
                                                           Equipment equipment,
                                                           FaultWorkOrder workOrder,
                                                           WorkOrderStatus current,
                                                           WorkOrderStatus target,
                                                           Long requestedAssigneeId) {
        ensureDiscrepancyTransitionAllowed(actor, current, target, requestedAssigneeId);
        workOrder.transitionTo(target);
        if (target == WorkOrderStatus.CLOSED) {
            discrepancyRefundSettler.settleIfRefundHalted(actor, equipment, workOrder);
        }
        auditLogService.record(actor, "WORK_ORDER_" + target.name(), "WORK_ORDER", workOrder.getId(),
                "对账差异工单从 " + current + " 流转到 " + target);
        return WorkOrderResponse.from(workOrder);
    }

    private static void ensureDiscrepancyTransitionAllowed(PlatformUser actor, WorkOrderStatus current,
                                                      WorkOrderStatus target, Long requestedAssigneeId) {
        if (actor.getRole() != UserRole.ADMIN) {
            throw BusinessException.forbidden("WORK_ORDER_CATEGORY_FORBIDDEN", "对账差异工单仅由管理员处理");
        }
        if (requestedAssigneeId != null) {
            throw BusinessException.badRequest(
                    "PAYMENT_DISCREPANCY_ASSIGNEE_FORBIDDEN", "对账差异工单不进入维修员派单流程");
        }
        if (!WorkOrderTransitions.discrepancyAllows(current, target)) {
            throw BusinessException.conflict(
                    "INVALID_WORK_ORDER_TRANSITION", "对账差异工单不能从 " + current + " 流转到 " + target);
        }
    }

    // ---------------------------------------------------------------- 列表

    @Transactional(readOnly = true)
    public Page<WorkOrderResponse> findAll(WorkOrderStatus status, WorkOrderPriority priority,
                                           Long equipmentId, Pageable pageable) {
        PlatformUser actor = currentUserService.getRequiredUser();
        return workOrderRepository.findAll(
                WorkOrderSpecifications.search(status, priority, equipmentId, actor), pageable)
                .map(WorkOrderResponse::from);
    }

    // ---------------------------------------------------------------- 以上各步共用

    /** 按全局的 Equipment -> FaultWorkOrder 顺序获取悲观锁。 */
    private LockedWorkOrder lockEquipmentAndWorkOrder(Long workOrderId) {
        Long equipmentId = workOrderRepository.findEquipmentIdById(workOrderId)
                .orElseThrow(() -> BusinessException.notFound("WORK_ORDER_NOT_FOUND", "故障工单不存在"));
        Equipment equipment = equipmentRepository.findByIdForUpdate(equipmentId)
                .orElseThrow(() -> BusinessException.notFound("EQUIPMENT_NOT_FOUND", "设备不存在"));
        FaultWorkOrder workOrder = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> BusinessException.notFound("WORK_ORDER_NOT_FOUND", "故障工单不存在"));
        return new LockedWorkOrder(equipment, workOrder);
    }

    private void assignWorkOrder(FaultWorkOrder workOrder, Equipment equipment, Long assigneeId, PlatformUser actor) {
        if (equipment.getStatus() == EquipmentStatus.RETIRED) {
            throw BusinessException.conflict("EQUIPMENT_RETIRED", "已退役设备不能接单或派单");
        }
        workOrder.assign(assigneeId);
        takeEquipmentOfflineFor(workOrder, equipment, actor);
    }

    private record LockedWorkOrder(Equipment equipment, FaultWorkOrder workOrder) {
    }

    /**
     * 已指派的工单总是让设备保持下线，所以不管设备当前状态如何都设置这个标志；否则关闭
     * 这张工单会让 sync() 在设备还在维修时就把它恢复。
     */
    private void takeEquipmentOfflineFor(FaultWorkOrder workOrder, Equipment equipment, PlatformUser actor) {
        workOrder.markEquipmentTakenOffline();
        if (equipment.getStatus() == EquipmentStatus.RETIRED
                || equipment.getStatus() == EquipmentStatus.MAINTENANCE) {
            return;
        }
        takeEquipmentOffline(equipment, actor);
    }

    private int takeEquipmentOffline(Equipment equipment, PlatformUser actor) {
        int cancelled = cancelOpenReservations(equipment.getId(), actor, null);
        equipment.markMaintenance();
        return cancelled;
    }

    private int cancelOwnOpenReservations(Long equipmentId, PlatformUser actor) {
        return cancelOpenReservations(equipmentId, actor, actor.getId());
    }

    private int cancelOpenReservations(Long equipmentId, PlatformUser actor, Long onlyRequesterId) {
        List<Reservation> open = reservationRepository.findByEquipmentIdAndStatusInForUpdate(
                equipmentId, OPEN_RESERVATIONS);
        Instant now = Instant.now();
        int cancelled = 0;
        for (Reservation reservation : open) {
            if (onlyRequesterId != null && !onlyRequesterId.equals(reservation.getRequesterId())) {
                continue;
            }
            // 和所有者自己取消走同一段状态流转，所以已付款的预约在这里也会退款，而不是被悄悄关闭。
            ReservationClosure closure = closureService.close(reservation, now);
            if (closure == ReservationClosure.NOT_CLOSEABLE) {
                continue;
            }
            cancelled += 1;
            auditLogService.record(actor, "RESERVATION_CANCELLED", "RESERVATION", reservation.getId(),
                    closure == ReservationClosure.REFUND_PENDING
                            ? "设备报修联动取消预约，退款处理中"
                            : "设备报修联动取消预约");
        }
        return cancelled;
    }
}
