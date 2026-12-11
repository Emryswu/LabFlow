package com.arthur.labops.workorder;

import org.springframework.data.jpa.domain.Specification;

import com.arthur.labops.equipment.EquipmentStatus;
import com.arthur.labops.user.PlatformUser;
import com.arthur.labops.user.UserRole;

/** Query filters for work-order lists. */
public final class WorkOrderSpecifications {

    private static final Specification<FaultWorkOrder> FAULT = (root, query, builder) ->
            builder.equal(root.get("category"), WorkOrderCategory.FAULT);

    private static final Specification<FaultWorkOrder> AVAILABLE_FOR_ASSIGNMENT = (root, query, builder) ->
            builder.and(
                    builder.equal(root.get("status"), WorkOrderStatus.SUBMITTED),
                    builder.notEqual(root.get("equipment").get("status"), EquipmentStatus.RETIRED));

    private WorkOrderSpecifications() {
    }

    public static Specification<FaultWorkOrder> claimable() {
        return FAULT.and(AVAILABLE_FOR_ASSIGNMENT);
    }

    public static Specification<FaultWorkOrder> visibleToTechnician(Long technicianId) {
        return FAULT.and(AVAILABLE_FOR_ASSIGNMENT.or((root, query, builder) ->
                builder.equal(root.get("assigneeId"), technicianId)));
    }

    /**
     * The list endpoint's filters, narrowed to what the caller may see: admins see
     * everything, technicians see claimable orders and their own, teachers see
     * fault orders, students see only the fault orders they reported.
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
