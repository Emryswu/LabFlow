package com.arthur.labops.workorder;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 工单下一步可以变成哪个状态。故障工单和支付差错共用表但不共用流程，所以各有一张映射。
 * 谁可以推进在 {@link WorkOrderService} 里检查。
 */
final class WorkOrderTransitions {

    /** 维修流程：SUBMITTED → ASSIGNED → IN_PROGRESS → RESOLVED → CLOSED。 */
    private static final Map<WorkOrderStatus, Set<WorkOrderStatus>> FAULT = Map.of(
            WorkOrderStatus.SUBMITTED, EnumSet.of(WorkOrderStatus.ASSIGNED, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.ASSIGNED, EnumSet.of(WorkOrderStatus.IN_PROGRESS, WorkOrderStatus.CANCELLED),
            WorkOrderStatus.IN_PROGRESS, EnumSet.of(WorkOrderStatus.RESOLVED),
            WorkOrderStatus.RESOLVED, EnumSet.of(WorkOrderStatus.CLOSED, WorkOrderStatus.IN_PROGRESS),
            WorkOrderStatus.CLOSED, EnumSet.noneOf(WorkOrderStatus.class),
            WorkOrderStatus.CANCELLED, EnumSet.noneOf(WorkOrderStatus.class));

    /**
     * 账务差错只共用这张表，不共用维修流程。它们只有管理员能处理，永远不会指派给设备
     * 技术员，因为指派普通维修工单这个操作同时也会让设备下线。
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
