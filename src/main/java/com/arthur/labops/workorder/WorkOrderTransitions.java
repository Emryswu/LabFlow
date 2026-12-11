package com.arthur.labops.workorder;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Which status a work order may move to next. Fault orders and payment
 * discrepancies share the table but not the workflow, so each has its own map.
 * Who may make a move is checked in {@link WorkOrderService}.
 */
final class WorkOrderTransitions {

    /** Repair workflow: SUBMITTED → ASSIGNED → IN_PROGRESS → RESOLVED → CLOSED. */
    private static final Map<WorkOrderStatus, Set<WorkOrderStatus>> FAULT = Map.of(
            WorkOrderStatus.SUBMITTED, EnumSet.of(WorkOrderStatus.ASSIGNED, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.ASSIGNED, EnumSet.of(WorkOrderStatus.IN_PROGRESS, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.IN_PROGRESS, EnumSet.of(WorkOrderStatus.RESOLVED),
            WorkOrderStatus.RESOLVED, EnumSet.of(WorkOrderStatus.CLOSED, WorkOrderStatus.IN_PROGRESS),
            WorkOrderStatus.CLOSED, EnumSet.noneOf(WorkOrderStatus.class),
            WorkOrderStatus.CANCELLED, EnumSet.noneOf(WorkOrderStatus.class));

    /**
     * Accounting discrepancies share the table, not the repair workflow. They are
     * admin-only and never get an equipment technician assignee, because assigning
     * a normal repair ticket is also the operation that takes equipment offline.
     */
    private static final Map<WorkOrderStatus, Set<WorkOrderStatus>> PAYMENT_DISCREPANCY = Map.of(
            WorkOrderStatus.SUBMITTED, EnumSet.of(WorkOrderStatus.IN_PROGRESS, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.ASSIGNED, EnumSet.noneOf(WorkOrderStatus.class),
            WorkOrderStatus.IN_PROGRESS, EnumSet.of(WorkOrderStatus.RESOLVED, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.RESOLVED, EnumSet.of(WorkOrderStatus.CLOSED, WorkOrderStatus.IN_PROGRESS),
            WorkOrderStatus.CLOSED, EnumSet.noneOf(WorkOrderStatus.class),
            WorkOrderStatus.CANCELLED, EnumSet.noneOf(WorkOrderStatus.class));

    private WorkOrderTransitions() {
    }

    static boolean faultAllows(WorkOrderStatus current, WorkOrderStatus target) {
        return FAULT.get(current).contains(target);
    }

    static boolean discrepancyAllows(WorkOrderStatus current, WorkOrderStatus target) {
        return PAYMENT_DISCREPANCY.get(current).contains(target);
    }
}
