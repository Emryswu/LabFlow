package com.arthur.labops.workorder;

import java.util.Set;

import org.springframework.data.jpa.domain.Specification;

import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

/** 工单列表的查询筛选。 */
public final class WorkOrderSpecifications {

    private static final Specification<FaultWorkOrder> FAULT = (root, query, builder) ->
            builder.equal(root.get("category"), WorkOrderCategory.FAULT);

    private static final Specification<FaultWorkOrder> AVAILABLE_FOR_ASSIGNMENT = (root, query, builder) ->
            builder.and(
                    builder.equal(root.get("status"), WorkOrderStatus.SUBMITTED),
                    builder.notEqual(root.get("equipment").get("status"), EquipmentStatus.RETIRED));

    private static final Set<WorkOrderStatus> IN_PROGRESS = Set.of(
            WorkOrderStatus.ASSIGNED, WorkOrderStatus.IN_PROGRESS, WorkOrderStatus.RESOLVED);

    private WorkOrderSpecifications() {
    }

    public static Specification<FaultWorkOrder> claimable() {
        return FAULT.and(AVAILABLE_FOR_ASSIGNMENT);
    }

    public static Specification<FaultWorkOrder> inProgressForTechnician(Long technicianId) {
        return FAULT.and((root, query, builder) -> builder.and(
                builder.equal(root.get("assigneeId"), technicianId),
                root.get("status").in(IN_PROGRESS)));
    }

    public static Specification<FaultWorkOrder> visibleToTechnician(Long technicianId) {
        return FAULT.and(AVAILABLE_FOR_ASSIGNMENT.or((root, query, builder) ->
                builder.equal(root.get("assigneeId"), technicianId)));
    }

    /**
     * 列表接口的筛选条件，收窄到调用方能看的范围：管理员看全部，技术员看可认领的和
     * 自己的工单，老师看故障工单，学生只看自己报修的故障工单。
     */
    static Specification<FaultWorkOrder> search(WorkOrderStatus status, WorkOrderPriority priority,
                                                Long equipmentId, PlatformUser actor) {
        Specification<FaultWorkOrder> specification = (root, query, builder) -> builder.conjunction();
        if (status != null) {
            specification = specification.and((root, query, builder) -> builder.equal(root.get("status"), status));
        }
        if (priority != null) {
            specification = specification.and((root, query, builder) -> builder.equal(root.get("priority"), priority));
        }
        if (equipmentId != null) {
            specification = specification.and((root, query, builder) ->
                    builder.equal(root.get("equipment").get("id"), equipmentId));
        }
        return scopeByRole(specification, actor);
    }

    private static Specification<FaultWorkOrder> scopeByRole(Specification<FaultWorkOrder> specification,
                                                             PlatformUser actor) {
        if (actor.getRole() == UserRole.TECHNICIAN) {
            return specification.and(visibleToTechnician(actor.getId()));
        }
        if (actor.getRole() == UserRole.ADMIN) {
            return specification;
        }
        Specification<FaultWorkOrder> faultOnly = specification.and(FAULT);
        if (actor.getRole() == UserRole.STUDENT) {
            return faultOnly.and((root, query, builder) ->
                    builder.equal(root.get("reporterId"), actor.getId()));
        }
        return faultOnly;
    }
}
